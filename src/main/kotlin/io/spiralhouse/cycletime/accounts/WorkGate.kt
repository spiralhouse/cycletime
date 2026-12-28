package io.spiralhouse.cycletime.accounts

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.infrastructure.http.answerUnlessGone
import io.spiralhouse.cycletime.infrastructure.http.heldRequestBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How many requests of signed-in callers are worked on at once. An answer takes many times its own
 * size in memory while it is put together, so without this a few callers can exhaust the heap.
 * Whoever finds no place waits, and is refused only before anything was done.
 *
 * One person gets at most half of the places and of the queue, and people who wait take turns.
 * Someone with nothing running or waiting may still join a queue that others have filled.
 */
class WorkGate(
    private val places: Int,
    private val maxWaiting: Int = 400,
    /** Request bodies held by those who wait. */
    private val maxWaitingBytes: Long = 8L * 1024 * 1024,
    private val maxWait: Duration = 20.seconds,
    /** How far beyond [maxWaiting] the queue may grow for people who have nothing in the server. */
    private val maxNewcomers: Int = 100
) {
    private val perPerson = (places / 2).coerceAtLeast(1)

    private class Waiter(val bytes: Int) {
        val turn = CompletableDeferred<Unit>()
    }

    // All guarded by `this`. The order of [queues] is the order in which people are served.
    private val held = HashMap<String, Int>()
    private val queues = LinkedHashMap<String, ArrayDeque<Waiter>>()
    private var inUse = 0
    private var waiting = 0
    private var waitingBytes = 0L

    /** One place in use. Leaving it a second time does nothing. */
    inner class Place(private val person: String) {
        private val left = AtomicBoolean()

        fun leave() {
            if (left.compareAndSet(false, true)) free(person)
        }
    }

    val used: Int get() = synchronized(this) { inUse }
    val queued: Int get() = synchronized(this) { waiting }

    /** A place for [person], after waiting for one if need be; null when the server is too busy. */
    suspend fun enter(person: String, bytes: Int = 0): Place? {
        val waiter = synchronized(this) {
            if (inUse < places && (held[person] ?: 0) < perPerson && person !in queues) {
                take(person)
                return Place(person)
            }
            if (full(person, bytes)) return null
            Waiter(bytes).also {
                queues.getOrPut(person) { ArrayDeque() }.addLast(it)
                waiting++
                waitingBytes += bytes
            }
        }
        var entered = false
        try {
            entered = withTimeoutOrNull(maxWait) { waiter.turn.await() } != null
            return if (entered) Place(person) else null
        } finally {
            if (!entered) withdraw(person, waiter)
        }
    }

    /** Whether the queue takes no further request of [person]'s with a body of [bytes]. */
    private fun full(person: String, bytes: Int): Boolean {
        val own = queues[person]?.size ?: 0
        val room = if (own == 0 && person !in held) maxWaiting + maxNewcomers else maxWaiting
        return waiting >= room || own >= maxWaiting / 2 || waitingBytes + bytes > maxWaitingBytes
    }

    /** Takes [waiter] out of the queue, or gives its place back if its turn had come meanwhile. */
    private fun withdraw(person: String, waiter: Waiter) = synchronized(this) {
        val queue = queues[person]
        if (queue != null && queue.remove(waiter)) {
            forget(waiter)
            if (queue.isEmpty()) queues.remove(person)
        } else if (waiter.turn.isCompleted) {
            free(person)
        }
    }

    private fun take(person: String) {
        inUse++
        held.merge(person, 1, Int::plus)
    }

    private fun forget(waiter: Waiter) {
        waiting--
        waitingBytes -= waiter.bytes
    }

    private fun free(person: String): Unit = synchronized(this) {
        inUse--
        held.compute(person) { _, count -> count?.minus(1)?.takeIf { it > 0 } }
        while (inUse < places) {
            val next = queues.keys.firstOrNull { (held[it] ?: 0) < perPerson } ?: return
            // To the back of the line, if there is more of theirs waiting.
            val queue = queues.remove(next)!!
            val waiter = queue.removeFirst()
            if (queue.isNotEmpty()) queues[next] = queue
            forget(waiter)
            take(next)
            waiter.turn.complete(Unit)
        }
    }
}

private val PlaceKey = AttributeKey<WorkGate.Place>("cycletime.work-place")
private const val BUSY =
    """{"error":"The server is busy and did not start this request: nothing was changed. Try again in a moment."}"""
private const val RETRY_AFTER_SECONDS = "5"

/**
 * Runs [work], which answers [call], in one of [person]'s places. The place is given back when the
 * answer is ready to be written (see [leaveWorkPlace]), so a slow reader never keeps one.
 *
 * @return false when the call was refused instead
 */
internal suspend fun WorkGate.serve(call: ApplicationCall, person: String, work: suspend () -> Unit): Boolean {
    val place = enter(person, call.heldRequestBody?.size ?: 0)
    if (place == null) {
        answerUnlessGone {
            call.response.header(HttpHeaders.RetryAfter, RETRY_AFTER_SECONDS)
            call.respondText(BUSY, ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
        }
        return false
    }
    call.attributes.put(PlaceKey, place)
    try {
        work()
    } finally {
        place.leave()
    }
    return true
}

internal fun ApplicationCall.leaveWorkPlace() {
    attributes.getOrNull(PlaceKey)?.leave()
}
