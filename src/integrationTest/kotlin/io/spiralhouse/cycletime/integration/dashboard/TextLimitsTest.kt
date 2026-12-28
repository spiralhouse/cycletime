package io.spiralhouse.cycletime.integration.dashboard

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.application.commands.UpdateIssueCommand
import io.spiralhouse.cycletime.application.dto.ProjectDto
import io.spiralhouse.cycletime.domain.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val LIMIT = 65_536
private const val REASON = 2_000

private val full = "d".repeat(LIMIT)
private val over = full + "d"

/** What every refusal of a description one character too long says. */
private fun String.refusesOneTooMany() {
    this shouldContain "65536"
    this shouldContain "65537"
    this shouldContain "Nothing was changed"
}

private fun quoted(text: String) = JsonPrimitive(text).toString()

private fun onTheWire(text: String) = quoted(text).toByteArray().size

private suspend fun DashboardServer.send(method: String, path: String, body: String): HttpResponse {
    val request: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Origin, "http://localhost")
        contentType(ContentType.Application.Json)
        setBody(body)
    }
    return if (method == "POST") browser.post(path, request) else browser.put(path, request)
}

private fun limits(test: suspend Seeded.(ProjectDto, IssueDto) -> Unit) = dashboardServer {
    val project = project("Alpha", "APP")
    val story = story(project, "First")
    Seeded(this, project, story).test(project, story)
}

private suspend fun Seeded.stored(id: IssueDto) = server.asAgent { server.issues.getIssue(id.id)!! }

class TextLimitsTest : StringSpec({

    "a description of 65,536 characters is taken and one more is refused, by the tools" {
        limits { _, story ->
            tool("issue_update_issue", "id" to "APP-1", "description" to full)
            shouldThrow<IllegalStateException> {
                tool("issue_update_issue", "id" to "APP-1", "title" to "Renamed", "description" to over)
            }.message!!.refusesOneTooMany()
            stored(story).title shouldBe "First"
            stored(story).description shouldBe full

            shouldThrow<IllegalStateException> {
                tool("issue_create_issue", "project" to "APP", "title" to "Second", "description" to over)
            }.message!!.refusesOneTooMany()
            shouldThrow<IllegalStateException> {
                tool("project_update_project", "project" to "APP", "description" to over)
            }.message!!.refusesOneTooMany()
            shouldThrow<IllegalStateException> {
                tool("project_create_project", "name" to "Beta", "description" to over)
            }.message!!.refusesOneTooMany()
            tool("project_list_projects").getValue("projects").toString() shouldNotContain "Beta"
            tool("issue_list_issues", "project" to "APP").getValue("issues").toString() shouldNotContain "Second"

            // Many at once: one that is too long, and none is made.
            shouldThrow<ValidationException> {
                server.asAgent {
                    server.issues.createIssues(
                        story.projectId!!,
                        listOf(NewIssue(title = "Third"), NewIssue(title = "Fourth", description = over))
                    )
                }
            }.message!!.refusesOneTooMany()
            tool("issue_list_issues", "project" to "APP").getValue("issues").toString() shouldNotContain "Third"

            // Counted as GitHub counts: a sign that takes two UTF-16 units is one character.
            tool("issue_update_issue", "id" to "APP-1", "description" to "\uD83D\uDE00".repeat(LIMIT))
        }
    }

    "the same holds for REST: issues, projects and workflows" {
        limits { project, story ->
            val projects = "/api/v1/projects"
            val issues = "$projects/${project.id.value}/issues"
            val workflows = "/api/v1/workflows"
            suspend fun refused(method: String, path: String, body: String) {
                val answer = server.send(method, path, body)
                answer.status shouldBe HttpStatusCode.BadRequest
                answer.bodyAsText().refusesOneTooMany()
            }

            server.send("PUT", "$issues/${story.id.value}", """{"description":${quoted(full)}}""").status shouldBe
                HttpStatusCode.OK
            refused("PUT", "$issues/${story.id.value}", """{"title":"Renamed","description":${quoted(over)}}""")
            refused("POST", issues, """{"title":"Second","type":"STORY","description":${quoted(over)}}""")
            refused("PUT", "$projects/${project.id.value}", """{"description":${quoted(over)}}""")
            refused("POST", projects, """{"name":"Beta","description":${quoted(over)}}""")
            val workflow = """"name":"Flow","initialStatus":"TODO","allowedStatuses":["TODO","DONE"]"""
            refused("POST", workflows, """{$workflow,"description":${quoted(over)}}""")
            val made = server.send("POST", workflows, """{$workflow,"description":${quoted(full)}}""")
            made.status shouldBe HttpStatusCode.Created
            val id = json(made.bodyAsText()).getValue("id").jsonPrimitive.content
            refused("PUT", "$workflows/$id", """{"description":${quoted(over)}}""")

            stored(story).title shouldBe "First"
            server.send("PUT", "$projects/${project.id.value}", """{"description":${quoted(full)}}""").status shouldBe
                HttpStatusCode.OK
            // Lists show the start of a description only.
            get(workflows).length shouldBeLessThan 10_000
            get(projects).length shouldBeLessThan 5_000
        }
    }

    "a note never makes a finish fail, is kept whole, and the longer text stays usable" {
        limits { _, story ->
            tool("issue_update_issue", "id" to "APP-1", "description" to full)
            tool("issue_create_issue", "project" to "APP", "title" to "Blocker")
            tool("issue_block_issue", "id" to "APP-1", "by" to "APP-2")
            val reason = "r".repeat(REASON)
            tool("issue_complete_issue", "id" to "APP-1", "force" to "true", "reason" to reason)

            val longer = stored(story).description!!
            stored(story).status shouldBe IssueStatus.DONE
            longer shouldContain full
            longer shouldContain reason

            // Other fields are saved around it, and writing it back unchanged is no change.
            tool("issue_update_issue", "id" to "APP-1", "priority" to "high")
            tool("issue_update_issue", "id" to "APP-1", "title" to "Renamed", "description" to longer)
            stored(story).description shouldBe longer
            tool("issue_get_issue", "id" to "APP-1").getValue("description").jsonPrimitive.content shouldBe longer
            shouldThrow<IllegalStateException> {
                tool("issue_update_issue", "id" to "APP-1", "description" to longer + "!")
            }.message!! shouldContain "Nothing was changed"
        }
    }

    "a reason too long is refused and nothing is changed, from a tool and from the dashboard" {
        limits { _, story ->
            val long = "r".repeat(REASON + 1)
            fun String.refused() {
                this shouldContain "2000"
                this shouldContain "2001"
                this shouldContain "Nothing was changed"
            }
            shouldThrow<IllegalStateException> {
                tool("issue_block_issue", "id" to "APP-1", "reason" to long)
            }.message!!.refused()
            tool("issue_start_issue", "id" to "APP-1")
            val move = arrayOf("issue" to story.id.value, "from" to "in_progress", "status" to "todo")
            server.submit("/dashboard/projects/APP/board", *move, "force" to "true", "reason" to long)
                .bodyAsText().refused()
            stored(story).status shouldBe IssueStatus.IN_PROGRESS
            stored(story).description shouldBe null
        }
    }

    "a list shows the start of a block reason, marked as cut; one task and the next task give it whole" {
        limits { _, story ->
            // A sign of two UTF-16 units sits where the cut falls, and is not split.
            val reason = "w".repeat(199) + "\uD83D\uDE00" + "x".repeat(500)
            val start = "w".repeat(199) + "..."
            tool("issue_create_issue", "project" to "APP", "title" to "Under it", "parent" to "APP-1", "type" to "subtask")
            tool("issue_block_issue", "id" to "APP-2", "reason" to reason)

            fun JsonElement.blocked(field: String = "blocked") = jsonObject.getValue(field).jsonPrimitive.content
            tool("issue_list_issues", "project" to "APP").getValue("issues").jsonArray
                .single { it.jsonObject["blocked"] != null }.blocked() shouldBe start
            tool("issue_get_issue", "id" to "APP-1").getValue("children").jsonArray.single().blocked() shouldBe start
            tool("project_get_status", "project" to "APP").getValue("blocked").jsonArray.single().blocked() shouldBe start
            json(resource("cycletime://issues")).getValue("issues").jsonArray
                .single { (it.jsonObject["blockedReason"] ?: JsonNull) != JsonNull }.blocked("blockedReason") shouldBe start

            val id = server.asAgent { server.issues.resolveId("APP-2") }.value
            tool("issue_get_issue", "id" to "APP-2").getValue("blocked").jsonPrimitive.content shouldBe reason
            json(resource("cycletime://issues/$id")).blocked("blockedReason") shouldBe reason

            // Nothing left that can start: the next-task answer says why, in full.
            tool("issue_block_issue", "id" to story.id.value, "reason" to reason)
            tool("session_get_next_task", "project" to "APP").toString() shouldContain reason
        }
    }

    "a task takes 50 labels and no more" {
        limits { _, story ->
            suspend fun label(count: Int) = server.asAgent {
                server.issues.updateIssue(UpdateIssueCommand(story.id, labels = (1..count).map { "l$it" }))
            }
            val answer = shouldThrow<ValidationException> { label(51) }.message!!
            answer shouldContain "cannot have more than 50 labels: it has 51. Nothing was changed."
            label(50).labels.size shouldBe 50
        }
    }

    "the largest answers about one task stay under half a megabyte" {
        limits { _, story ->
            // Quotes are the worst a description does to JSON inside JSON, and to a page.
            for ((kind, text) in listOf("plain text" to full, "all quotes" to "\"".repeat(LIMIT))) {
                tool("issue_update_issue", "id" to "APP-1", "description" to text)
                val sizes = mapOf(
                    "page" to get("/dashboard/issues/${story.id.value}").toByteArray().size,
                    // Over MCP the answer is JSON inside a JSON string.
                    "tool issue_get_issue" to onTheWire(tool("issue_get_issue", "id" to "APP-1").toString()),
                    "next task" to onTheWire(tool("session_get_next_task", "project" to "APP").toString()),
                    "resource" to onTheWire(resource("cycletime://issues/${story.id.value}")),
                    "REST issue" to get("/api/v1/projects/${story.projectId?.value}/issues/${story.id.value}")
                        .toByteArray().size
                )
                println("LARGEST $kind: $sizes")
                sizes.values.max() shouldBeLessThan 500_000
            }
        }
    }
})
