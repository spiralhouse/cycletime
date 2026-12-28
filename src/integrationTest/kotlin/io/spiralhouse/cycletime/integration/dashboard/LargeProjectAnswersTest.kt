package io.spiralhouse.cycletime.integration.dashboard

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.dto.ProjectDto
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Stories under one epic. All but the last wait for the last, which is far beyond the first page. */
private const val STORIES = 249
private const val ALL = STORIES + 1
private const val PAGE = 100

/** In every description, so that a list which carries descriptions is seen to. */
private const val MARK = "DESCRIPTION-OF"

private fun description(of: String) = "$MARK $of. " + "lorem ipsum ".repeat(200)

internal class Seeded(val server: DashboardServer, val project: ProjectDto, val epic: IssueDto) {
    private var session: String? = null

    suspend fun story(number: Int): String = server.asAgent { server.issues.resolveId("APP-$number") }.value

    private suspend fun rpc(method: String, params: JsonObject): HttpResponse =
        server.browser.post("/mcp") {
            header(HttpHeaders.Host, "localhost:8080")
            header(HttpHeaders.Origin, "http://localhost:8080")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header("MCP-Protocol-Version", "2025-06-18")
            session?.let { header("Mcp-Session-Id", it) }
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", method)
                    put("params", params)
                }.toString()
            )
        }

    private suspend fun result(method: String, params: JsonObject): JsonObject {
        if (session == null) {
            val started = rpc(
                "initialize",
                json(
                    """{"protocolVersion":"2025-06-18","capabilities":{},""" +
                        """"clientInfo":{"name":"test","version":"1"}}"""
                )
            )
            session = started.headers["Mcp-Session-Id"]
        }
        val body = rpc(method, params).bodyAsText()
        val text = if (body.startsWith("{")) body else body.substringAfter("data:")
        val reply = json(text)
        return checkNotNull(reply["result"]) { text }.jsonObject
    }

    suspend fun resource(uri: String): String =
        result("resources/read", buildJsonObject { put("uri", uri) })
            .getValue("contents").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content

    suspend fun tool(name: String, vararg args: Pair<String, String>): JsonObject {
        val answer = result(
            "tools/call",
            buildJsonObject {
                put("name", name)
                putJsonObject("arguments") { args.forEach { put(it.first, it.second) } }
            }
        )
        val text = answer.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        check(answer["isError"]?.jsonPrimitive?.content != "true") { text }
        return json(text)
    }

    suspend fun get(path: String): String = server.browser.get(path).bodyAsText()
}

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
private fun JsonObject.items(name: String): List<JsonElement> = get(name)?.jsonArray.orEmpty()
private fun JsonObject.text(name: String): String? = get(name)?.jsonPrimitive?.content
private fun JsonObject.number(name: String): Int = getValue(name).jsonPrimitive.int
/** `next` is null or left out when there is nothing further. */
private fun JsonObject.nextOrNull(): JsonElement = get("next") ?: JsonNull
private fun JsonElement.field(name: String): String = jsonObject.getValue(name).jsonPrimitive.content

private fun largeProject(test: suspend Seeded.() -> Unit) = dashboardServer {
    val project = asAgent {
        projects.createProject(CreateProjectCommand("Large", description("project"), "APP"))
    }
    val epic = asAgent {
        issues.createIssue(
            CreateIssueCommand(
                "The epic", description = description("epic"), type = IssueType.EPIC, projectId = project.id
            )
        )
    }
    val items = (2..ALL).map { number ->
        NewIssue(
            title = "Story $number",
            ref = "s$number",
            description = description("story $number "),
            parent = "APP-1",
            blockedBy = if (number < ALL) listOf("s$ALL") else emptyList()
        )
    }
    items.chunked(ALL).forEach { asAgent { issues.createIssues(project.id, it) } }
    Seeded(this, project, epic).test()
}

class LargeProjectAnswersTest : StringSpec({

    "the issues resource is a page without descriptions that says how many there are and how to go on" {
        largeProject {
            val seen = mutableListOf<String>()
            var uri: String? = "cycletime://issues"
            while (uri != null) {
                val text = resource(uri)
                text.length shouldBeLessThan 100_000
                text shouldNotContain MARK
                val page = json(text)
                page.number("totalCount") shouldBe ALL
                page.text("one")!! shouldContain "cycletime://issues/{id}"
                seen += page.items("issues").map { it.field("id") }
                uri = page.text("next")
            }
            seen.toSet() shouldHaveSize ALL
            seen shouldHaveSize ALL

            resource("cycletime://issues/${story(7)}") shouldContain description("story 7 ")
            json(resource("cycletime://issues?offset=200&limit=20")).items("issues") shouldHaveSize 20
        }
    }

    "the project lists carry only the start of a description, and one project a page of ids" {
        largeProject {
            val list = json(resource("cycletime://projects"))
            list.number("totalCount") shouldBe 1
            list.items("projects").single().jsonObject.number("issueCount") shouldBe ALL
            list.items("projects").single().field("description") shouldBe description("project").take(200) + "..."

            val one = json(resource("cycletime://projects/${project.id.value}"))
            one.text("description") shouldBe description("project")
            one.number("issueCount") shouldBe ALL
            one.items("issues") shouldHaveSize PAGE
            one.text("more")!! shouldContain "cycletime://issues?project=${project.id.value}"
            json(resource("cycletime://issues?project=${project.id.value}")).number("totalCount") shouldBe ALL
        }
    }

    "the next task, its order and its blockers are worked out over all tasks, not one page" {
        largeProject {
            // Only the last story can start; finishing it frees the first one.
            tool("session_get_next_task", "project" to "APP").getValue("task").field("key") shouldBe "APP-$ALL"
            tool("session_get_next_task", "project" to "APP").getValue("task").field("description") shouldBe
                description("story $ALL ")
            val done = tool("issue_complete_issue", "id" to "APP-$ALL")
            done.items("unblocked") shouldHaveSize PAGE / 2
            done.number("unblockedTotal") shouldBe STORIES - 1
            done.getValue("next").jsonObject.getValue("task").field("key") shouldBe "APP-2"
            tool("project_get_status", "project" to "APP").number("ready") shouldBe STORIES - 1
        }
    }

    "lists of tasks say how many there are when they show a part" {
        largeProject {
            val first = tool("issue_list_issues", "project" to "APP", "limit" to "100")
            first.items("issues") shouldHaveSize PAGE
            first.number("total") shouldBe ALL
            first.toString() shouldNotContain MARK
            val second = tool("issue_list_issues", "project" to "APP", "limit" to "100", "cursor" to first.text("cursor")!!)
            second.number("total") shouldBe ALL

            tool("issue_list_issues", "project" to "APP", "text" to "$MARK story 7 ").items("issues")
                .single().field("key") shouldBe "APP-7"

            val epicShown = tool("issue_get_issue", "id" to "APP-1")
            epicShown.text("description") shouldBe description("epic")
            epicShown.items("children") shouldHaveSize PAGE
            epicShown.number("childrenTotal") shouldBe STORIES
            val rest = tool("issue_get_issue", "id" to "APP-1", "offset" to "200")
            rest.items("children") shouldHaveSize STORIES - 200
            rest.items("children").last().field("key") shouldBe "APP-$ALL"

            val blocker = tool("issue_get_issue", "id" to "APP-$ALL")
            blocker.items("blocks") shouldHaveSize PAGE
            blocker.number("blocksTotal") shouldBe STORIES - 1

            (2..121).forEach { tool("issue_delete_issue", "id" to "APP-$it") }
            val deleted = tool("issue_list_deleted_issues", "project" to "APP")
            deleted.items("issues") shouldHaveSize PAGE
            deleted.number("total") shouldBe 120
            tool("issue_list_deleted_issues", "project" to "APP", "offset" to "100").items("issues") shouldHaveSize 20
        }
    }

    "the REST lists and hierarchy are pages without descriptions" {
        largeProject {
            val base = "/api/v1/projects/${project.id.value}"
            val listText = get("$base/issues")
            listText shouldNotContain MARK
            val list = json(listText)
            list.items("issues") shouldHaveSize PAGE
            list.number("totalCount") shouldBe ALL
            list.text("next") shouldBe "$base/issues?offset=100&limit=100"
            json(get("$base/issues?offset=200")).items("issues") shouldHaveSize 50

            get("$base/issues/${story(7)}") shouldContain description("story 7 ")

            val treeText = get("$base/issues/${epic.id.value}/hierarchy")
            val tree = json(treeText)
            tree.getValue("issue").field("description") shouldBe description("epic")
            tree.items("children") shouldHaveSize PAGE
            tree.items("children").toString() shouldNotContain MARK
            tree.number("totalChildren") shouldBe STORIES
            tree.text("next") shouldBe "$base/issues/${epic.id.value}/hierarchy?offset=100&limit=100"

            get("/api/v1/projects") shouldNotContain description("project")
            get("/api/v1/dashboard") shouldNotContain description("project")
            val one = json(get(base))
            one.items("issueIds") shouldHaveSize PAGE
            one.number("issueCount") shouldBe ALL
        }
    }

    "the dashboard's JSON and pages show parts and say of how many" {
        largeProject {
            val treeText = get("/api/v1/dashboard/projects/${project.id.value}")
            val tree = json(treeText)
            tree.items("epics").toString() shouldNotContain MARK
            tree.getValue("statistics").jsonObject.number("totalIssues") shouldBe ALL
            tree.getValue("page").jsonObject.number("total") shouldBe ALL
            tree.items("epics").single().jsonObject.getValue("children").jsonArray shouldHaveSize PAGE - 1

            val page = get("/dashboard/issues/${epic.id.value}")
            page shouldContain "1 to 50 of $STORIES"
            page shouldNotContain "Story 60<"
            get("/dashboard/issues/${epic.id.value}?from=50") shouldContain "51 to 100 of $STORIES"
        }
    }

    "an offset at the end of the numbers or past the end of the list, or a limit of 0, is no error" {
        largeProject {
            val base = "/api/v1/projects/${project.id.value}"
            val hierarchy = "$base/issues/${epic.id.value}/hierarchy"
            val tree = "/api/v1/dashboard/projects/${project.id.value}"
            val subtasks = "/api/v1/dashboard/stories/${story(2)}/subtasks"
            val issuePage = "/dashboard/issues/${epic.id.value}"

            suspend fun answer(path: String): HttpResponse =
                server.browser.get(path).also { withClue(path) { it.status shouldBe HttpStatusCode.OK } }

            for (offset in listOf(Int.MAX_VALUE, Int.MAX_VALUE - 40, 100_000)) {
                val past = "?offset=$offset&limit=100"
                listOf("$base/issues", "/api/v1/projects", hierarchy, "/api/v1/workflows").forEach { path ->
                    json(answer(path + past).bodyAsText()).nextOrNull() shouldBe JsonNull
                }
                json(answer(tree + past).bodyAsText()).getValue("page").jsonObject.nextOrNull() shouldBe JsonNull
                answer("/api/v1/dashboard$past").headers[HttpHeaders.Link] shouldBe null
                answer(subtasks + past).headers[HttpHeaders.Link] shouldBe null

                listOf("issues", "projects", "sessions", "sessions/active").forEach { name ->
                    val page = json(resource("cycletime://$name$past"))
                    page.items(name.substringBefore('/')).shouldBeEmpty()
                    page.text("next") shouldBe null
                }

                // Past the end a page offers no further one, and the way back leads to the last entries.
                val related = answer("$issuePage?from=$offset").bodyAsText()
                related shouldContain "None of $STORIES"
                related shouldContain "from=${STORIES - 50}"
                related shouldNotContain ">Next<"
                val table = answer("/dashboard/projects/APP/issues?page=$offset&size=100").bodyAsText()
                table shouldContain "201 to $ALL of $ALL issues" // the last page there is
                table shouldNotContain "id=\"next\""
                answer("/dashboard?page=$offset")

                val shown = tool("issue_get_issue", "id" to "APP-1", "offset" to "$offset")
                shown.items("children").shouldBeEmpty()
                shown.number("childrenTotal") shouldBe STORIES
                tool("project_list_projects", "offset" to "$offset").number("total") shouldBe 1
                tool("issue_list_deleted_issues", "offset" to "$offset").items("issues").shouldBeEmpty()
            }

            // A part that is not the whole list says how long the list is, also when the list is short.
            tool("issue_get_issue", "id" to "APP-2", "offset" to "1").number("blockedByTotal") shouldBe 1

            val none = json(answer("$base/issues?limit=0").bodyAsText())
            none.items("issues") shouldHaveSize 1
            none.text("next") shouldBe "$base/issues?offset=1&limit=1"
            json(answer("$hierarchy?limit=0").bodyAsText()).items("children") shouldHaveSize 1
            json(answer("$tree?limit=0").bodyAsText()).getValue("page").jsonObject.number("limit") shouldBe 1
            answer("/api/v1/dashboard?limit=0")
            answer("$subtasks?limit=0")
            json(resource("cycletime://issues?limit=0")).items("issues") shouldHaveSize 1
            answer("/dashboard/projects/APP/issues?size=0")
        }
    }

    "an offset or limit that is no number from 0 up is the caller's mistake, not the server's" {
        largeProject {
            val base = "/api/v1/projects/${project.id.value}"
            listOf(
                "$base/issues",
                "/api/v1/projects",
                "/api/v1/dashboard",
                "/api/v1/dashboard/projects/${project.id.value}",
                "/api/v1/dashboard/stories/${story(2)}/subtasks"
            ).forEach { path ->
                listOf("offset=-1", "limit=many", "offset=2147483648").forEach { query ->
                    withClue("$path?$query") {
                        server.browser.get("$path?$query").status shouldBe HttpStatusCode.BadRequest
                    }
                }
            }
        }
    }

    "saving a task whose description was not read leaves the description alone" {
        largeProject {
            tool("session_get_next_task", "project" to "APP")
            tool("issue_start_issue", "id" to "APP-$ALL")
            tool("issue_update_issue", "id" to "APP-1", "priority" to "high")
            tool("issue_complete_issue", "id" to "APP-$ALL")
            resource("cycletime://issues/${story(ALL)}") shouldContain description("story $ALL ")
            resource("cycletime://issues/${epic.id.value}") shouldContain description("epic")

            tool("issue_complete_issue", "id" to "APP-1", "force" to "true", "reason" to "over")
            val after = json(resource("cycletime://issues/${epic.id.value}")).text("description")!!
            after shouldContain description("epic")
            after shouldContain "Forced complete"
        }
    }
})
