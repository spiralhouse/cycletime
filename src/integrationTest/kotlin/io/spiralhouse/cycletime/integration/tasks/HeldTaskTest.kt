package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.application.commands.UpdateIssueStatusCommand
import io.spiralhouse.cycletime.application.exceptions.StatusChangeRefusedException
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.minutes

/** A task that a live session holds cannot be taken from it by changing its status some other way. */
class HeldTaskTest : StringSpec({
    lateinit var h: ToolHarness
    lateinit var a: ToolHarness.Agent
    lateinit var b: ToolHarness.Agent

    beforeEach {
        h = ToolHarness()
        a = h.Agent("alice")
        b = h.Agent("bob")
        h.plan(a, "mine")
    }
    afterEach { h.close() }

    suspend fun status() = a.call("issue_get_issue", "id" to "APP-1").str("status")
    suspend fun aliceStillHoldsIt() = b.refusal("issue_start_issue", "id" to "APP-1") shouldContain "another session"

    "no status change takes a held task without force" {
        a.call("issue_start_issue", "id" to "APP-1")

        for (to in listOf("todo", "in_review", "canceled", "done")) {
            val refusal = b.refusal("issue_update_issue", "id" to "APP-1", "status" to to)
            refusal shouldContain "another session is working on it"
            refusal shouldContain "force=true with a reason"
        }
        b.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "another session is working on it"

        status() shouldBe "in_progress"
        aliceStillHoldsIt()
    }

    "a task only offered to a session is held too" {
        a.next() shouldBe "APP-1"

        b.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "offered to another session"
        b.refusal("issue_update_issue", "id" to "APP-1", "status" to "canceled") shouldContain "offered"
    }

    "force with a reason takes it over, and the task says so" {
        a.call("issue_start_issue", "id" to "APP-1")

        b.refusal("issue_update_issue", "id" to "APP-1", "status" to "todo", "force" to true) shouldContain "reason"
        b.call(
            "issue_update_issue", "id" to "APP-1", "status" to "todo",
            "force" to true, "reason" to "alice asked me to"
        )

        val description = b.call("issue_get_issue", "id" to "APP-1").str("description")!!
        description shouldContain "another session is working on it"
        description shouldContain "alice asked me to"
        b.call("issue_start_issue", "id" to "APP-1")
    }

    "the session that holds a task changes it as before" {
        a.call("issue_start_issue", "id" to "APP-1")
        a.call("issue_update_issue", "id" to "APP-1", "status" to "todo")
        a.call("issue_start_issue", "id" to "APP-1")
        a.call("issue_complete_issue", "id" to "APP-1")

        status() shouldBe "done"
    }

    "the plain status command, as the REST API sends it, is held to the same rule" {
        a.call("issue_start_issue", "id" to "APP-1")
        val id = b.inContext { h.issueService.resolveId("APP-1") }

        val refused = runCatching {
            b.inContext { h.issueService.updateStatus(UpdateIssueStatusCommand(id, IssueStatus.TODO)) }
        }.exceptionOrNull()
        (refused is StatusChangeRefusedException) shouldBe true
        refused!!.message!! shouldContain "force=true"

        b.inContext {
            h.issueService.updateStatus(
                UpdateIssueStatusCommand(id, IssueStatus.TODO, force = true, reason = "cleaning up")
            )
        }
        status() shouldBe "todo"
        b.call("issue_start_issue", "id" to "APP-1")
    }

    "blocking someone else's task does not free it for the taking" {
        a.call("issue_start_issue", "id" to "APP-1")

        b.call("issue_block_issue", "id" to "APP-1", "reason" to "waiting for a key")
        b.call("issue_unblock_issue", "id" to "APP-1")

        aliceStillHoldsIt()
        b.refusal("issue_complete_issue", "id" to "APP-1") shouldContain "another session"
    }

    "canceling or forcing a parent does not end held work under it unnoticed" {
        a.call("issue_create_issue", "title" to "part", "parent" to "APP-1")
        a.call("issue_start_issue", "id" to "APP-2")

        b.refusal("issue_update_issue", "id" to "APP-1", "status" to "canceled") shouldContain
            "APP-2: another session is working on it"
        a.call("issue_get_issue", "id" to "APP-2").str("status") shouldBe "in_progress"

        b.call("issue_update_issue", "id" to "APP-1", "status" to "canceled", "force" to true, "reason" to "dropped")
        a.call("issue_get_issue", "id" to "APP-2").str("status") shouldBe "canceled"
    }

    "deleting a held task needs force and a reason, which stay with it" {
        a.call("issue_start_issue", "id" to "APP-1")

        val refusal = b.refusal("issue_delete_issue", "id" to "APP-1")
        refusal shouldContain "Cannot delete APP-1: another session is working on it"
        refusal shouldContain "force=true with a reason"
        b.refusal("issue_delete_issue", "id" to "APP-1", "force" to true) shouldContain "reason"
        status() shouldBe "in_progress"

        b.call("issue_delete_issue", "id" to "APP-1", "force" to true, "reason" to "no longer wanted")
        b.call("issue_restore_issue", "id" to "APP-1")
        b.call("issue_get_issue", "id" to "APP-1").str("description")!! shouldContain "no longer wanted"
    }

    "deleting a parent of a held task is refused too" {
        a.call("issue_create_issue", "title" to "part", "parent" to "APP-1")
        a.call("issue_start_issue", "id" to "APP-2")

        b.refusal("issue_delete_issue", "id" to "APP-1") shouldContain "APP-2: another session is working on it"
        a.call("issue_get_issue", "id" to "APP-2").str("status") shouldBe "in_progress"

        b.call("issue_delete_issue", "id" to "APP-1", "force" to true, "reason" to "dropped")
    }

    "the holder deletes its own task, and anyone deletes one whose session ended" {
        a.call("issue_create_issue", "title" to "second")
        a.call("issue_start_issue", "id" to "APP-1")
        a.call("issue_delete_issue", "id" to "APP-1")

        a.call("issue_start_issue", "id" to "APP-2")
        a.inContext { h.nextTasks.interrupted("alice") }
        b.call("issue_delete_issue", "id" to "APP-2")
    }

    "a session that ended, however it ended, holds nothing back" {
        val endings = listOf<suspend () -> Unit>(
            { h.nextTasks.release("alice") },
            { h.nextTasks.interrupted("alice") },
            { h.time.advance(31.minutes) }
        )
        for ((n, end) in endings.withIndex()) {
            val key = a.call("issue_create_issue", "title" to "complete $n").str("key")!!
            val other = a.call("issue_create_issue", "title" to "update $n").str("key")!!
            a.call("issue_start_issue", "id" to key)
            a.call("issue_start_issue", "id" to other)
            b.refusal("issue_complete_issue", "id" to key) shouldContain "another session"

            a.inContext { end() }

            b.call("issue_complete_issue", "id" to key)
            b.call("issue_update_issue", "id" to other, "status" to "todo")
        }
    }
})
