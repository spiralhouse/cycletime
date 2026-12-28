package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.plainSessionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration.Companion.minutes

/**
 * A session that only the MCP server knows cannot say when it is over, so what it holds does not
 * refuse the same person's next session.
 */
class OwnSessionHoldTest : StringSpec({
    lateinit var h: ToolHarness
    lateinit var old: ToolHarness.Agent
    lateinit var new: ToolHarness.Agent
    lateinit var bridge: ToolHarness.Agent

    val ann = Principal("ann", "Ann", setOf("team"), isLocalOwner = false)
    val bob = Principal("bob", "Bob", setOf("team"), isLocalOwner = false)

    fun plain(name: String, person: Principal = Principal.local) =
        h.Agent(plainSessionName(person, name), person = person)

    beforeEach {
        h = ToolHarness()
        old = plain("old")
        new = plain("new")
        bridge = h.Agent("bridge-1")
        h.plan(bridge, "first", "second", "third")
    }
    afterEach { h.close() }

    suspend fun task() = bridge.call("issue_get_issue", "id" to "APP-1")

    "two plain sessions of one person are never given the same task" {
        old.call("issue_start_issue", "id" to "APP-1")

        new.next() shouldBe "APP-2"
    }

    "not when they ask at the same moment either" {
        repeat(20) { round ->
            val sessions = listOf(plain("a$round"), plain("b$round"))
            val given = coroutineScope { sessions.map { async(Dispatchers.Default) { it.next() } }.awaitAll() }
            given[0] shouldNotBe given[1]
            sessions.forEach { session -> session.inContext { h.nextTasks.release(session.session) } }
        }
    }

    "the next session is told how to go on with what the earlier one had started" {
        old.call("issue_start_issue", "id" to "APP-1")

        val answer = new.call("session_get_next_task")

        answer.str("resume")!! shouldContain "APP-1"
        answer.str("resume")!! shouldContain "issue_start_issue"
    }

    "starting takes the hold over and says from whom" {
        old.call("issue_start_issue", "id" to "APP-1")
        h.time.advance(5.minutes)

        val answer = new.call("issue_start_issue", "id" to "APP-1")

        answer.str("takenOver")!! shouldContain "another session of yours (Claude Code, last heard 5 min ago)"
        new.next() shouldBe "APP-1"
    }

    "the session it was taken from is told, and cannot finish or undo it" {
        old.call("issue_start_issue", "id" to "APP-1")
        new.call("issue_start_issue", "id" to "APP-1")

        old.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "another session of yours took it over"
        old.refusal("issue_update_issue", "id" to "APP-1", "status" to "todo") shouldContain "took it over"
        old.refusal("issue_block_issue", "id" to "APP-1", "reason" to "stuck") shouldContain "took it over"
        task().str("status") shouldBe "in_progress"

        new.call("issue_complete_issue", "id" to "APP-1")

        old.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "has finished it"
        old.refusal("issue_update_issue", "id" to "APP-1", "status" to "todo") shouldContain "took it over"
        old.refusal("issue_update_issue", "id" to "APP-1", "status" to "done") shouldContain "took it over"
        task().str("status") shouldBe "done"
    }

    "the earlier session can take the task back by starting it, and then the other one is told" {
        old.call("issue_start_issue", "id" to "APP-1")
        new.call("issue_start_issue", "id" to "APP-1")

        old.call("issue_start_issue", "id" to "APP-1").str("takenOver")!! shouldContain "another session of yours"

        new.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "took it over"
        old.call("issue_complete_issue", "id" to "APP-1").str("done") shouldBe "APP-1"
    }

    "finishing without starting takes it over too" {
        old.call("issue_start_issue", "id" to "APP-1")

        new.call("issue_complete_issue", "id" to "APP-1").str("takenOver")!! shouldContain "APP-1"

        old.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "has finished it"
    }

    "force with a reason still works for the session it was taken from" {
        old.call("issue_start_issue", "id" to "APP-1")
        new.call("issue_complete_issue", "id" to "APP-1")

        old.call(
            "issue_update_issue", "id" to "APP-1", "status" to "todo", "force" to true, "reason" to "not done"
        )

        task().str("status") shouldBe "todo"
    }

    "another person is refused as before" {
        val hers = plain("s1", ann)
        val his = plain("s2", bob)
        hers.call("issue_start_issue", "id" to "APP-1")

        his.refusal("issue_start_issue", "id" to "APP-1") shouldContain "another session is working on it"
        his.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "another session is working on it"
        his.call("session_get_next_task").str("resume").shouldBeNull()
        plain("s3", ann).call("issue_start_issue", "id" to "APP-1").str("takenOver")!! shouldContain "yours"
    }

    "what a bridge holds is refused to the same person's other sessions, as before" {
        bridge.call("issue_start_issue", "id" to "APP-1")

        new.refusal("issue_start_issue", "id" to "APP-1") shouldContain "another session is working on it"
        h.Agent("bridge-2").refusal("issue_complete_issue", "id" to "APP-1") shouldContain "another session"
        new.call("session_get_next_task").str("resume").shouldBeNull()
    }

    "a bridge is not refused by what a plain session holds" {
        old.call("issue_start_issue", "id" to "APP-1")

        bridge.call("issue_start_issue", "id" to "APP-1").str("takenOver")!! shouldContain "yours"
    }

    "what an ended session had is offered first to the same person, and to others only after the hold" {
        val hers = plain("s1", ann)
        hers.call("issue_start_issue", "id" to "APP-2")
        hers.inContext { h.nextTasks.ended(hers.session) }

        plain("s2", bob).next() shouldBe "APP-1"
        plain("s2", bob).refusal("issue_start_issue", "id" to "APP-2") shouldContain "another session"

        val again = plain("s3", ann).call("session_get_next_task")
        again.obj("task")!!.str("key") shouldBe "APP-2"
        again.str("why")!! shouldContain "interrupted"
    }

    "the hold of an ended session runs out for everybody at the normal time" {
        val hers = plain("s1", ann)
        hers.call("issue_start_issue", "id" to "APP-2")
        h.time.advance(20.minutes)
        hers.next()
        hers.inContext { h.workspaces.touch() }
        hers.inContext { h.nextTasks.ended(hers.session) }

        h.time.advance(29.minutes)
        plain("s2", bob).next() shouldBe "APP-1"
        h.time.advance(2.minutes)
        plain("s4", bob).next() shouldBe "APP-2"
    }
})
