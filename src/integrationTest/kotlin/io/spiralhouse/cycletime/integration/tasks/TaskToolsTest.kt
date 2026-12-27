package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.application.config.RetentionConfig
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedWorkflowRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

class TaskToolsTest : StringSpec({
    lateinit var h: ToolHarness
    lateinit var a: ToolHarness.Agent
    lateinit var b: ToolHarness.Agent

    beforeEach {
        h = ToolHarness()
        a = h.Agent("a")
        b = h.Agent("b")
    }
    afterEach { h.close() }

    "a plan is worked in dependency order and completion says what it unblocked" {
        h.plan(a)
        a.call(
            "issue_create_issue_hierarchy",
            "items" to listOf(
                mapOf("ref" to "api", "title" to "API", "blockedBy" to listOf("db")),
                mapOf("ref" to "db", "title" to "Schema")
            )
        )

        a.next() shouldBe "APP-2"
        a.call("issue_start_issue", "id" to "APP-2")
        val done = a.call("issue_complete_issue", "id" to "APP-2")

        done.keys("unblocked") shouldContainExactly listOf("APP-1")
        done.obj("next")!!.obj("task")!!.str("key") shouldBe "APP-1"
    }

    "the preview after completing reserves nothing" {
        h.plan(a, "one", "two")
        a.call("issue_complete_issue", "id" to "APP-1")

        b.next() shouldBe "APP-2"
    }

    "an offered task is not ready for another session, and says who has it" {
        h.plan(a, "one")
        a.next() shouldBe "APP-1"
        h.time.advance(3.minutes)

        b.next().shouldBeNull()
        val issue = b.call("issue_get_issue", "id" to "APP-1")
        issue.str("ready").shouldBeNull()
        issue.str("claim") shouldBe "offered to another session 3 min ago"
        b.call("project_get_status").str("ready") shouldBe "0"
        a.call("issue_get_issue", "id" to "APP-1").str("ready") shouldBe "true"
    }

    "concurrent sessions are never given the same task" {
        h.plan(a, *(1..12).map { "task $it" }.toTypedArray())

        val offered = coroutineScope { (1..12).map { async { h.Agent("s$it").next() } }.awaitAll() }

        offered.toSet().size shouldBe 12
    }

    "interrupted work is the next session's first answer, and says so" {
        h.plan(a, "one", "two")
        a.call("issue_start_issue", "id" to "APP-2")
        a.inContext { h.nextTasks.interrupted("a") }

        val answer = b.call("session_get_next_task")

        answer.obj("task")!!.str("key") shouldBe "APP-2"
        answer.str("why")!! shouldContain "interrupted"
    }

    "a session that dies before starting leaves its offered task first in line" {
        h.plan(a, "one", "two")
        a.call("issue_set_priority", "id" to "APP-2", "priority" to "high")
        a.next() shouldBe "APP-2"
        a.call("issue_set_priority", "id" to "APP-1", "priority" to "urgent")
        a.inContext { h.nextTasks.interrupted("a") }

        b.next() shouldBe "APP-2"
    }

    "a session that ends cleanly drops what it was only offered" {
        h.plan(a, "one", "two")
        a.next() shouldBe "APP-1"
        a.inContext { h.nextTasks.release("a") }

        val answer = b.call("session_get_next_task")

        answer.obj("task")!!.str("key") shouldBe "APP-1"
        answer.str("why")!! shouldContain "first in project order"
    }

    "other sessions' work in progress is named" {
        h.plan(a, "one", "two")
        a.call("issue_start_issue", "id" to "APP-1")

        b.call("session_get_next_task").keys("alsoInProgress").single() shouldContain "APP-1"
        b.refusal("issue_start_issue", "id" to "APP-1") shouldContain "another session"
    }

    "an unlinked folder never uses another folder's project" {
        h.plan(a, "one")
        val stranger = h.Agent("c", "/work/other")

        stranger.refusal("session_get_next_task") shouldContain "APP (App)"
        stranger.refusal("issue_create_issue", "title" to "stray") shouldContain "project_link_folder"
        stranger.refusal("issue_list_issues") shouldContain "not linked"
        stranger.refusal("project_get_status") shouldContain "not linked"
        a.call("issue_list_issues").list("issues").size shouldBe 1

        stranger.call("project_link_folder", "project" to "APP")
        stranger.next() shouldBe "APP-1"
    }

    "naming a project does not link the folder, and subfolders count as linked" {
        h.plan(a, "one")
        val stranger = h.Agent("c", "/work/other")

        stranger.call("issue_create_issue", "title" to "two", "project" to "APP")
        stranger.refusal("session_get_next_task") shouldContain "not linked"
        h.Agent("d", "/work/app/src/main").call("issue_list_issues").list("issues").size shouldBe 2
    }

    "a request without a folder may use the only project" {
        h.plan(a, "one")

        h.Agent("c", folder = null).next() shouldBe "APP-1"
    }

    "cycles are refused, also through parents" {
        h.plan(a, "one", "two")
        a.call("issue_update_issue", "id" to "APP-2", "addBlockedBy" to listOf("APP-1"))
        a.refusal("issue_update_issue", "id" to "APP-1", "addBlockedBy" to listOf("APP-2"))
        a.call("issue_create_issue", "title" to "sub", "parent" to "APP-1")

        a.refusal("issue_update_issue", "id" to "APP-3", "addBlockedBy" to listOf("APP-1"))
        a.refusal("issue_update_issue", "id" to "APP-3", "addBlockedBy" to listOf("APP-2"))
    }

    "a failed bulk plan creates nothing" {
        h.plan(a)
        a.refusal(
            "issue_create_issue_hierarchy",
            "items" to listOf(
                mapOf("ref" to "x", "title" to "X", "blockedBy" to listOf("y")),
                mapOf("ref" to "y", "title" to "Y", "blockedBy" to listOf("x"))
            )
        )

        a.call("issue_list_issues").list("issues").size shouldBe 0
    }

    "finishing past open blockers needs force and a reason, which is kept" {
        h.plan(a, "one", "two")
        a.call("issue_block_issue", "id" to "APP-2", "by" to listOf("APP-1"))

        a.refusal("issue_complete_issue", "id" to "APP-2") shouldContain "APP-1"
        a.refusal("issue_complete_issue", "id" to "APP-2", "force" to true) shouldContain "reason"
        a.call("issue_complete_issue", "id" to "APP-2", "force" to true, "reason" to "shipped by hand")

        a.call("issue_get_issue", "id" to "APP-2").str("description")!! shouldContain "shipped by hand"
    }

    "every accepted field is saved and unknown ones are refused" {
        h.plan(a, "one")
        a.call(
            "issue_update_issue", "id" to "APP-1", "title" to "new", "description" to "why",
            "priority" to "urgent", "assignee" to "kim", "estimate" to 3, "position" to 7,
            "labels" to listOf("api"), "status" to "todo"
        )

        val issue = a.call("issue_get_issue", "id" to "APP-1")
        listOf("title", "description", "priority", "assignee", "estimate", "position", "status")
            .map { issue.str(it) } shouldContainExactly
            listOf("new", "why", "urgent", "kim", "3", "7", "todo")
        issue.keys("labels") shouldContainExactly listOf("api")
        a.refusal("issue_update_issue", "id" to "APP-1", "colour" to "red") shouldContain "colour"
    }

    "a parent follows its subtasks" {
        h.plan(a, "story")
        a.call("issue_create_issue", "title" to "sub", "parent" to "APP-1")
        suspend fun status() = a.call("issue_get_issue", "id" to "APP-1").str("status")

        a.call("issue_start_issue", "id" to "APP-2")
        status() shouldBe "in_progress"
        a.call("issue_complete_issue", "id" to "APP-2")
        status() shouldBe "done"
        a.call("issue_create_issue", "title" to "more", "parent" to "APP-1")
        status() shouldBe "in_progress"
    }

    "keys are not reused after a delete" {
        h.plan(a, "one")
        a.call("issue_delete_issue", "id" to "APP-1")

        a.call("issue_create_issue", "title" to "two").str("key") shouldBe "APP-2"
    }

    "restoring a project brings back what was deleted with it, and no more" {
        h.plan(a, "kept", "dropped")
        a.call("issue_delete_issue", "id" to "APP-2")
        h.time.advance(1.minutes)
        a.call("project_delete_project", "project" to "APP")

        a.refusal("issue_restore_issue", "id" to "APP-1") shouldContain "App"
        a.call("project_restore_project", "project" to "APP").str("restoredIssues") shouldBe "1"

        a.call("issue_list_issues").keys("issues") shouldContainExactly listOf("APP-1")
        a.call("issue_restore_issue", "id" to "APP-2")
    }

    "old deletions are purged, with everything that refers to them" {
        h.plan(a, "one", "two", "three")
        a.call("issue_update_issue", "id" to "APP-2", "addBlockedBy" to listOf("APP-1"), "labels" to listOf("x"))
        a.call("issue_create_issue", "title" to "sub", "parent" to "APP-3")
        a.call("project_delete_project", "project" to "APP")
        h.time.advance(31.days)
        val retention = DataRetentionService(
            h.projects, h.issues, ExposedWorkflowRepository(h.time, h.database),
            ExposedAuditLogRepository(h.time, h.database), h.time, h.unitOfWork, RetentionConfig()
        )

        val result = retention.purgeExpiredDeletions()

        result.issues shouldBe 4
        result.projects shouldBe 1
    }

    "a project with issues can be purged by hand" {
        h.plan(a, "one", "two")
        a.call("issue_update_issue", "id" to "APP-2", "addBlockedBy" to listOf("APP-1"))
        a.call("project_delete_project", "project" to "APP")
        val id = h.unitOfWork.execute { h.projects.findDeleted().single().id }

        h.unitOfWork.execute { h.projects.purge(id) }

        h.unitOfWork.execute { h.issues.findDeleted().size } shouldBe 0
    }

    "the tool list stays small" {
        val chars = h.tools.entries.sumOf { (name, tool) ->
            name.length + tool.description.length + tool.parametersSchema.toString().length +
                (tool.title?.length ?: 0) + 80
        }

        (chars / 4) shouldBeLessThan 3500
    }
})
