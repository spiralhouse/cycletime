package io.spiralhouse.cycletime.mcp.tools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.test.utils.PlanningToolsFixture
import kotlinx.serialization.json.*
import java.util.UUID

/**
 * Behaviour of the tools a planner relies on: create_issue, update_issue, list_issues,
 * get_next_task and execute_workflow_stage, over an in-memory H2 database.
 */
class PlanningToolsTest : StringSpec({

    lateinit var tools: PlanningToolsFixture
    lateinit var project: String

    beforeEach {
        tools = PlanningToolsFixture.inMemory()
        project = tools.createProject()
    }

    afterEach { tools.close() }

    // create_issue

    "create_issue stores estimate, status and dependencies" {
        val first = tools.createIssue(project, "first")
        val second = tools.createIssue(project, "second") {
            put("estimate", 5)
            put("status", "TODO")
            putJsonArray("dependencies") { add(first) }
        }

        val issue = tools.getIssue(second)
        issue["status"]!!.jsonPrimitive.content shouldBe "TODO"
        issue["estimate"]!!.jsonObject["value"]!!.jsonPrimitive.int shouldBe 5
        tools.dependencies(second) shouldContainExactly listOf(first)
    }

    "create_issue creates nothing when any part is invalid" {
        val existing = tools.createIssue(project, "existing")
        val invalid: List<JsonObjectBuilder.() -> Unit> = listOf(
            { putJsonArray("dependencies") { add(existing); add(UUID.randomUUID().toString()) } },
            { putJsonArray("dependencies") { add(existing); add(existing) } },
            { put("dependencies", existing) },
            { put("status", "IN_PROGRESS") },
            { put("status", "nonsense") },
            { put("estimate", 4) },
            { put("estimate", "large") },
            { put("type", "EPIC"); put("estimate", 3) }
        )

        invalid.forEach { extra ->
            tools.call("issue_create_issue") {
                put("title", "rejected")
                put("projectId", project)
                extra()
            }.isFailure shouldBe true
        }

        tools.listIds { put("projectId", project) } shouldContainExactly listOf(existing)
    }

    // update_issue

    "update_issue applies status, assignee and dependency changes" {
        val a = tools.createIssue(project, "a")
        val b = tools.createIssue(project, "b")
        val c = tools.createIssue(project, "c") { putJsonArray("dependencies") { add(a) } }

        val result = tools.call("issue_update_issue") {
            put("id", c)
            put("status", "TODO")
            put("assigneeId", "worker-1")
            putJsonArray("addDependencies") { add(b) }
            putJsonArray("removeDependencies") { add(a) }
        }.getOrThrow().jsonObject

        result["status"]!!.jsonPrimitive.content shouldBe "TODO"
        result["assigneeId"]!!.jsonPrimitive.content shouldBe "worker-1"
        tools.dependencies(c) shouldContainExactly listOf(b)
    }

    "update_issue changes nothing on an illegal transition, a cycle or an unknown dependency" {
        val a = tools.createIssue(project, "a")
        val b = tools.createIssue(project, "b") { putJsonArray("dependencies") { add(a) } }
        val c = tools.createIssue(project, "c") { putJsonArray("dependencies") { add(b) } }
        val before = tools.getIssue(a)

        val failures = mapOf<String, JsonObjectBuilder.() -> Unit>(
            "Cannot transition from BACKLOG to DONE" to { put("status", "DONE") },
            "circular dependency" to { putJsonArray("addDependencies") { add(c) } },
            "depend on itself" to { putJsonArray("addDependencies") { add(a) } },
            "not found" to { putJsonArray("addDependencies") { add(UUID.randomUUID().toString()) } }
        )

        failures.forEach { (message, change) ->
            val result = tools.call("issue_update_issue") {
                put("id", a)
                put("title", "renamed")
                put("assigneeId", "worker-1")
                change()
            }
            result.exceptionOrNull()?.message shouldContain message
            tools.getIssue(a) shouldBe before
        }
    }

    // list_issues

    "list_issues filters by project and status" {
        val other = tools.createProject()
        val backlog = tools.createIssue(project, "backlog")
        val todo = tools.createIssue(project, "todo") { put("status", "TODO") }
        val elsewhere = tools.createIssue(other, "elsewhere") { put("status", "TODO") }

        tools.listIds { put("projectId", project) } shouldContainExactlyInAnyOrder listOf(backlog, todo)
        tools.listIds { put("status", "TODO") } shouldContainExactlyInAnyOrder listOf(todo, elsewhere)
        tools.listIds { put("projectId", project); put("status", "TODO") } shouldContainExactly listOf(todo)
        tools.listIds { put("projectId", project); put("status", "TODO"); put("includeDeleted", true) }
            .shouldContainExactly(listOf(todo))
        tools.call("issue_list_issues") { put("status", "nonsense") }.isFailure shouldBe true
    }

    // get_next_task

    "get_next_task prefers the most transitive dependents, then the oldest" {
        val older = tools.createIssue(project, "older")
        val younger = tools.createIssue(project, "younger")
        val root = tools.createIssue(project, "root")
        val middle = tools.createIssue(project, "middle") { putJsonArray("dependencies") { add(root) } }
        tools.createIssue(project, "leaf") { putJsonArray("dependencies") { add(middle) } }

        val order = (1..3).map { tools.claim(project)["task"]!!.jsonObject["id"]!!.jsonPrimitive.content }

        order shouldContainExactly listOf(root, older, younger)
    }

    "get_next_task without claim changes nothing" {
        val task = tools.createIssue(project, "task")

        val result = tools.call("session_get_next_task") { put("projectId", project) }.getOrThrow().jsonObject

        result["task"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe task
        result["inProgress"]!!.jsonPrimitive.int shouldBe 0
        tools.getIssue(task)["status"]!!.jsonPrimitive.content shouldBe "BACKLOG"
    }

    "get_next_task claims for the assignee and reports the counts" {
        val story = tools.createIssue(project, "story")
        val task = tools.createIssue(project, "task") {
            put("type", "SUBTASK")
            put("parentId", story)
        }
        tools.createIssue(project, "waiting") { putJsonArray("dependencies") { add(task) } }

        val claimed = tools.claim(project, "worker-1")

        claimed["task"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe task
        claimed["task"]!!.jsonObject["status"]!!.jsonPrimitive.content shouldBe "IN_PROGRESS"
        claimed["task"]!!.jsonObject["assigneeId"]!!.jsonPrimitive.content shouldBe "worker-1"
        claimed["remaining"]!!.jsonPrimitive.int shouldBe 2
        claimed["inProgress"]!!.jsonPrimitive.int shouldBe 1
        claimed["blocked"]!!.jsonPrimitive.int shouldBe 1

        // The story has a child, so it is never a task itself
        tools.claim(project)["task"] shouldBe JsonNull
    }

    "get_next_task releases a dependent only when its dependency is DONE" {
        val first = tools.createIssue(project, "first")
        val second = tools.createIssue(project, "second") { putJsonArray("dependencies") { add(first) } }
        tools.claim(project)

        tools.setStatus(first, "IN_REVIEW")
        tools.claim(project)["task"] shouldBe JsonNull

        tools.setStatus(first, "DONE")
        tools.claim(project)["task"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe second
    }

    "get_next_task rejects a missing or unknown project" {
        tools.call("session_get_next_task").isFailure shouldBe true
        tools.call("session_get_next_task") { put("projectId", UUID.randomUUID().toString()) }
            .exceptionOrNull()?.message shouldContain "not found"
    }

    "get_next_task and list_issues use a fixed number of queries on 200 tasks" {
        var previous = tools.createIssue(project, "task 0")
        for (i in 1 until 200) {
            previous = tools.createIssue(project, "task $i") {
                if (i % 2 == 0) putJsonArray("dependencies") { add(previous) }
            }
        }

        tools.countQueries { tools.call("session_get_next_task") { put("projectId", project) }.getOrThrow() }
            .shouldBeLessThanOrEqual(4)
        tools.countQueries { tools.claim(project) }.shouldBeLessThanOrEqual(5)
        tools.countQueries { tools.call("issue_list_issues") { put("projectId", project) }.getOrThrow() }
            .shouldBeLessThanOrEqual(2)
        tools.countQueries { tools.call("issue_list_issues").getOrThrow() }.shouldBeLessThanOrEqual(6)
    }

    // execute_workflow_stage

    "execute_workflow_stage moves the issue and returns its status and next stages" {
        val workflow = tools.createWorkflow()
        val issue = tools.createIssue(project, "task") { put("status", "TODO") }

        val result = tools.executeStage(workflow, issue, "IN_PROGRESS").getOrThrow().jsonObject

        result["status"]!!.jsonPrimitive.content shouldBe "IN_PROGRESS"
        result["nextStages"]!!.jsonArray.map { it.jsonPrimitive.content } shouldContainExactlyInAnyOrder
            listOf("IN_REVIEW", "TODO")
        tools.getIssue(issue)["status"]!!.jsonPrimitive.content shouldBe "IN_PROGRESS"

        tools.executeStage(workflow, issue, "IN_REVIEW").isSuccess shouldBe true
        tools.executeStage(workflow, issue, "DONE").isSuccess shouldBe true
        tools.getIssue(issue)["status"]!!.jsonPrimitive.content shouldBe "DONE"
    }

    "execute_workflow_stage fails and changes nothing when it cannot move the issue" {
        val workflow = tools.createWorkflow()
        val issue = tools.createIssue(project, "task") { put("status", "TODO") }
        val unknown = UUID.randomUUID().toString()

        // DONE is in the workflow but not reachable from TODO; CANCELED is not in the workflow
        tools.executeStage(workflow, issue, "DONE").isFailure shouldBe true
        tools.executeStage(workflow, issue, "CANCELED").isFailure shouldBe true
        tools.executeStage(workflow, issue, "analysis").isFailure shouldBe true
        tools.executeStage(workflow, unknown, "IN_PROGRESS").isFailure shouldBe true
        tools.executeStage(unknown, issue, "IN_PROGRESS").isFailure shouldBe true
        tools.call("workflow_execute_workflow_stage") {
            put("workflowId", workflow)
            put("stage", "IN_PROGRESS")
        }.exceptionOrNull()?.message shouldContain "issueId is required"

        tools.getIssue(issue)["status"]!!.jsonPrimitive.content shouldBe "TODO"
    }
})
