package io.spiralhouse.cycletime.infrastructure.persistence

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.jetbrains.exposed.sql.Key
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private const val ATTEMPTS = 30

// What Exposed itself allows any other database error, such as two inserts of one new row
private const val ATTEMPTS_OTHERWISE = 3
private const val MAX_WAIT_MILLIS = 100L

// H2: deadlock, "another transaction updated this row", and a lock not given in time
private val COLLISIONS = setOf("40001", "90131")
private val BUSY = COLLISIONS + "HYT00"

private fun Throwable.hasSqlState(states: Set<String>): Boolean =
    generateSequence(this) { it.cause }.any { it is SQLException && it.sqlState in states }

/** What to tell whoever asked for work that [isDatabaseBusy]. */
const val DATABASE_BUSY_MESSAGE = "Other work was changing the same data, so nothing was saved. Try again"

/** Whether the work was given up because other work was changing the same rows. */
fun Throwable.isDatabaseBusy(): Boolean = hasSqlState(BUSY)

/** The collision that means a transaction has to start again, whoever caught it on the way out. */
private val collision = Key<Throwable>()
private val savepoints = AtomicLong()

/**
 * A transaction that starts again when it collides with another writer, running the whole block
 * anew: the block must not change anything outside itself except the database.
 *
 * Inside a transaction that is already running on [database], the block is a part of it: the same
 * connection, committed or taken back with the rest, and only the outer one starts again. A part
 * that fails takes back what it wrote and nothing else, so catching its failure is safe.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> retryingTransaction(
    database: Database,
    block: suspend Transaction.() -> T
): T {
    val running = TransactionManager.currentOrNull()
    if (running != null && running.db == database) return running.part(block)
    var attempt = 1
    while (true) {
        try {
            return newSuspendedTransaction(transactionContext(), database) {
                maxAttempts = 1
                whole(block)
            }
        } catch (e: Exception) {
            waitOrGiveUp(e, attempt++)
        }
    }
}

/** Once a part has collided, nothing the outer block does can stand: only the collision leaves it. */
private suspend fun <T> Transaction.whole(block: suspend Transaction.() -> T): T {
    val result = runCatching { block() }
    if (result.exceptionOrNull() !is CancellationException) getUserData(collision)?.let { throw it }
    return result.getOrThrow()
}

@Suppress("TooGenericExceptionCaught")
private suspend fun <T> Transaction.part(block: suspend Transaction.() -> T): T {
    val before = connection.setSavepoint("part_${savepoints.incrementAndGet()}")
    val result = try {
        block()
    } catch (e: Throwable) {
        // After a collision the database may already have taken back everything, savepoint included
        if (e.hasSqlState(COLLISIONS)) putUserData(collision, e)
        if (getUserData(collision) == null) connection.rollback(before)
        throw e
    }
    connection.releaseSavepoint(before)
    return result
}

private suspend fun waitOrGiveUp(error: Exception, attempt: Int) {
    // A collision or a lock timeout counts however it has been wrapped
    if (error is CancellationException || error !is SQLException && !error.hasSqlState(BUSY)) throw error
    val allowed = if (error.hasSqlState(COLLISIONS)) ATTEMPTS else ATTEMPTS_OTHERWISE
    if (attempt >= allowed) throw error
    // Waits differ, so that the same writers do not meet again
    delay(Random.nextLong(1, minOf(MAX_WAIT_MILLIS, attempt * 5L) + 1))
}
