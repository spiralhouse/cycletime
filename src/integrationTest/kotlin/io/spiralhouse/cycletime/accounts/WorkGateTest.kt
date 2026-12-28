package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

class WorkGateTest : StringSpec({

    "one person gets half of the places, so another is served at once" {
        runTest {
            val gate = WorkGate(places = 4)
            val own = List(2) { gate.enter("ann").shouldNotBeNull() }
            val third = async(start = CoroutineStart.UNDISPATCHED) { gate.enter("ann") }
            gate.queued shouldBe 1

            gate.enter("ben").shouldNotBeNull()
            currentTime shouldBe 0

            own[0].leave()
            third.await().shouldNotBeNull()
        }
    }

    "people who wait take turns, however many requests each of them has" {
        runTest {
            val gate = WorkGate(places = 2)
            val first = listOf(gate.enter("ann")!!, gate.enter("ben")!!)
            val served = mutableListOf<String>()
            (List(4) { "cid" } + "dee").forEach { person ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val place = gate.enter(person)!!
                    served += person
                    delay(1.seconds)
                    place.leave()
                }
            }
            first[0].leave()
            delay(10.seconds)

            served shouldBe listOf("cid", "dee", "cid", "cid", "cid")
        }
    }

    "a full queue, too many held bytes and too long a wait refuse, and leave nothing behind" {
        runTest {
            val gate = WorkGate(places = 2, maxWaiting = 4, maxWaitingBytes = 100)
            val busy = listOf(gate.enter("ann")!!, gate.enter("ben")!!)
            val waiting = listOf("cid", "cid").map { async(start = CoroutineStart.UNDISPATCHED) { gate.enter(it, 40) } }

            gate.enter("cid").shouldBeNull() // half of the queue is as much as one person gets
            gate.enter("dee", 30).shouldBeNull() // over the bytes
            currentTime shouldBe 0
            gate.enter("dee", 20).shouldBeNull() // waited as long as anyone does
            currentTime shouldBe 20_000
            waiting.forEach { it.await().shouldBeNull() }

            gate.queued shouldBe 0
            busy.forEach { it.leave(); it.leave() }
            gate.used shouldBe 0
        }
    }

    "someone with nothing running or waiting may still join a full queue, up to a bound" {
        runTest {
            val gate = WorkGate(places = 2, maxWaiting = 4, maxWaitingBytes = 100, maxNewcomers = 2)
            val busy = listOf(gate.enter("ann")!!, gate.enter("ben")!!)
            listOf("cid", "cid", "dee", "dee").forEach { launch(start = CoroutineStart.UNDISPATCHED) { gate.enter(it) } }

            gate.enter("ann").shouldBeNull() // has a request running
            gate.enter("cid").shouldBeNull() // has requests waiting
            gate.enter("eve", 101).shouldBeNull() // the bytes limit holds for newcomers too
            currentTime shouldBe 0
            val eve = async(start = CoroutineStart.UNDISPATCHED) { gate.enter("eve") }
            val fay = async(start = CoroutineStart.UNDISPATCHED) { gate.enter("fay") }
            gate.queued shouldBe 6
            gate.enter("gus").shouldBeNull() // the bound
            currentTime shouldBe 0

            busy.forEach { it.leave() } // cid's and dee's turns come first
            gate.queued shouldBe 4
            eve.cancelAndJoin()
            fay.cancelAndJoin()
        }
    }

    "who leaves while waiting is out of the queue" {
        runTest {
            val gate = WorkGate(places = 2)
            val busy = listOf(gate.enter("ann")!!, gate.enter("ben")!!)
            val gone = async(start = CoroutineStart.UNDISPATCHED) { gate.enter("cid") }
            gone.cancelAndJoin()

            gate.queued shouldBe 0
            busy.forEach { it.leave() }
            gate.used shouldBe 0
        }
    }

    "after ten thousand requests that end in every way, no place is in use" {
        runTest {
            val gate = WorkGate(places = 8, maxWaiting = 100, maxWait = 2.seconds)
            val random = Random(1)
            var served = 0
            var refused = 0
            repeat(10_000) {
                val person = "p${random.nextInt(5)}"
                val work = random.nextLong(0, 200)
                val hangUp = random.nextBoolean() && random.nextBoolean()
                val job = launch {
                    val place = gate.enter(person, random.nextInt(0, 1000))
                    if (place == null) {
                        refused++
                        return@launch
                    }
                    try {
                        delay(work)
                        served++
                    } finally {
                        place.leave()
                    }
                }
                if (hangUp) launch { delay(random.nextLong(0, 3000)); job.cancel() }
                delay(random.nextLong(0, 20))
            }
            delay(1.seconds * 600)

            (served > 1000) shouldBe true
            (refused > 100) shouldBe true
            gate.used shouldBe 0
            gate.queued shouldBe 0
            List(4) { gate.enter("p$it", 8 * 1024 * 1024 / 4) }.forEach { it.shouldNotBeNull() }
        }
    }

    "a turn that comes to someone who is just leaving is given back" {
        runTest {
            val gate = WorkGate(places = 2)
            val busy = listOf(gate.enter("ann")!!, gate.enter("ben")!!)
            val entered = CompletableDeferred<Unit>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.enter("cid")
                entered.complete(Unit)
            }
            busy[0].leave() // cid's turn
            job.cancelAndJoin() // before it could take it

            entered.isCompleted shouldBe false
            busy[1].leave()
            gate.used shouldBe 0
        }
    }
})
