package io.spiralhouse.cycletime.accounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.util.UUID

private const val SECRET_WORD = "zebra"
private val OPERATOR = "o".repeat(32)

/** One team's member with an agent token, and what that team stored. */
private class Tenant(val user: User, val team: Team, val token: String, val workspace: String) {
    var session: String? = null
    lateinit var projectId: String
    lateinit var projectKey: String
    val issueKeys = mutableListOf<String>()
    val issueIds = mutableListOf<String>()
}

private class Server(private val builder: ApplicationTestBuilder) {
    lateinit var team: TeamServer
    lateinit var database: Database
    lateinit var application: Application
    val github = FakeGitHub()
    val client: HttpClient = builder.createClient { followRedirects = false }

    suspend fun start() {
        builder.environment {
            config = MapApplicationConfig(
                "database.url" to
                    "jdbc:h2:mem:tenant-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "database.driver" to "org.h2.Driver"
            )
        }
        builder.application {
            application = this
            attributes.put(TeamServerFactory) { db, time ->
                database = db
                val config = TeamModeConfig(BASE, "s".repeat(32), "id", "secret", teamCreators = setOf("*"), metricsToken = OPERATOR)
                TeamServer(config, db, time, github).also { team = it }
            }
            val home = Files.createTempDirectory("team-home").toString()
            val settings = RuntimeSettings.fromEnvironment(
                mapOf("CYCLETIME_MODE" to "team", "CYCLETIME_HOME" to home)
            )
            module(ServerContext(settings, Security(RunMode.TEAM)))
        }
        builder.startApplication()
    }

    suspend fun tenant(login: String, teamName: String): Tenant {
        val user = team.accounts.signIn(GitHubUser(login.hashCode().toLong(), login))
        val created = team.accounts.createTeam(user.id, teamName)
        val (_, token) = team.credentials.createToken(user.id, created.id, "agent", 1)
        return Tenant(user, created, token, "/work/$login")
    }

    suspend fun teammate(of: Tenant, login: String): Tenant {
        val user = team.accounts.signIn(GitHubUser(login.hashCode().toLong(), login))
        val (_, invitation) = team.accounts.invite(of.user.id, of.team.id, Role.MEMBER)
        team.accounts.acceptInvitation(user.id, invitation)
        val (_, token) = team.credentials.createToken(user.id, of.team.id, "agent", 1)
        return Tenant(user, of.team, token, "/work/$login")
    }

    suspend fun rpc(tenant: Tenant, method: String, params: JsonObject, workspace: String = tenant.workspace): String {
        val response = client.request("/mcp") {
            this.method = HttpMethod.Post
            header(HttpHeaders.Authorization, "Bearer ${tenant.token}")
            header("X-CycleTime-Workspace", workspace)
            header("X-CycleTime-Client-Session", "agent-${tenant.user.login}")
            tenant.session?.let { header("Mcp-Session-Id", it) }
            header(HttpHeaders.Accept, "application/json")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", method)
                put("params", params)
            }.toString())
        }
        val body = response.bodyAsText()
        check(response.status == HttpStatusCode.OK) { "$method: ${response.status} $body" }
        tenant.session = response.headers["Mcp-Session-Id"]
        return body
    }

    suspend fun call(tenant: Tenant, tool: String, args: JsonObject, workspace: String = tenant.workspace): String =
        rpc(tenant, "tools/call", buildJsonObject {
            put("name", tool)
            put("arguments", args)
        }, workspace)

    /** The JSON a successful tool returned. */
    suspend fun result(tenant: Tenant, tool: String, vararg args: Pair<String, Any>): JsonObject {
        val body = call(tenant, tool, json(*args))
        val result = Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
        check(result["isError"]?.jsonPrimitive?.content != "true") { "$tool: $body" }
        val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        return Json.parseToJsonElement(text).jsonObject
    }

    suspend fun fill(tenant: Tenant, projectName: String, key: String, prefix: String) {
        val project = result(tenant, "project_create_project", "name" to projectName, "key" to key)
        tenant.projectKey = project["key"]!!.jsonPrimitive.content
        tenant.projectId = project["id"]!!.jsonPrimitive.content
        (1..3).forEach { n ->
            val issue = result(
                tenant, "issue_create_issue",
                "title" to "$prefix task $n", "description" to "$prefix notes $n",
                "labels" to listOf("${prefix}label"), "assignee" to "${prefix}person"
            )
            tenant.issueKeys += issue["key"]!!.jsonPrimitive.content
            tenant.issueIds += issue["id"]!!.jsonPrimitive.content
        }
    }

    /** Every row a team owns, so that any change by someone else shows. */
    fun snapshot(tenant: Tenant): List<String> = transaction(database) {
        val projects = "SELECT id FROM projects WHERE team_id = '${tenant.team.id}'"
        val issues = "SELECT id FROM issues WHERE project_id IN ($projects)"
        listOf(
            "SELECT * FROM projects WHERE team_id = '${tenant.team.id}' ORDER BY id",
            "SELECT * FROM issues WHERE project_id IN ($projects) ORDER BY id",
            "SELECT * FROM issue_dependencies WHERE blocker_id IN ($issues) OR blocked_id IN ($issues) ORDER BY id",
            "SELECT * FROM issue_labels WHERE issue_id IN ($issues) ORDER BY issue_id, label",
            "SELECT * FROM workspaces WHERE path LIKE '${tenant.user.id}:%' ORDER BY path",
            "SELECT * FROM memberships WHERE team_id = '${tenant.team.id}' ORDER BY user_id",
            "SELECT * FROM api_tokens WHERE team_id = '${tenant.team.id}' AND revoked_at IS NOT NULL"
        ).flatMap { sql ->
            exec(sql) { rows ->
                val columns = rows.metaData.columnCount
                generateSequence { if (rows.next()) (1..columns).joinToString("|") { "${rows.getString(it)}" } else null }
                    .toList()
            }.orEmpty()
        }
    }

    /** Every method and path the running server answers. */
    fun browser(): HttpClient = builder.cookieClient()

    suspend fun createClientFor(tenant: Tenant): HttpClient {
        val browser = browser()
        val start = browser.request("/sign-in/github")
        val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=")
        browser.request("/sign-in/callback?code=${github.codeFor(tenant.user.login)}&state=$state")
        return browser
    }

    fun createClient(block: io.ktor.client.HttpClientConfig<*>.() -> Unit) = builder.createClient(block)

    fun routes(): List<Pair<HttpMethod, String>> {
        fun walk(node: RoutingNode): List<RoutingNode> = listOf(node) + node.children.flatMap(::walk)
        return walk(application.plugin(RoutingRoot)).mapNotNull { node ->
            val selector = node.selector as? HttpMethodRouteSelector ?: return@mapNotNull null
            val path = node.parent.toString().replace(Regex("/\\([^)]*\\)"), "").ifEmpty { "/" }
            selector.method to path
        }.distinct()
    }
}

private fun ApplicationTestBuilder.cookieClient() = createClient {
    install(io.ktor.client.plugins.cookies.HttpCookies)
    followRedirects = false
}

private fun element(value: Any): JsonElement = when (value) {
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is List<*> -> JsonArray(value.map { element(it!!) })
    else -> JsonPrimitive(value.toString())
}

private fun json(vararg fields: Pair<String, Any>) = JsonObject(fields.associate { it.first to element(it.second) })

/** Fails if [body] shows anything of the other team that the caller did not send themselves. */
private fun assertNoLeak(body: String, sent: List<String>, context: String) {
    var rest = body.lowercase()
    sent.sortedByDescending { it.length }.forEach { rest = rest.replace(it.lowercase(), "") }
    if (SECRET_WORD in rest) error("Leak through $context: $body")
}

private fun server(block: suspend Server.(a: Tenant, b: Tenant) -> Unit) = testApplication {
    val server = Server(this)
    server.start()
    val a = server.tenant("ann", "Acme")
    val b = server.tenant("bea", "Stripes")
    server.fill(a, "Anteater", "ANT", "ant")
    server.fill(b, "Zebra Launch", "ZED", SECRET_WORD)
    server.block(a, b)
}

class CrossTenantTest : StringSpec({

    "each team works with its own tasks through the same tools" {
        server { a, b ->
            result(a, "session_get_next_task").toString() shouldContain "ant task 1"
            result(b, "session_get_next_task").toString() shouldContain "zebra task 1"
            result(a, "project_list_projects").toString().let {
                it shouldContain "Anteater"
                it shouldNotContain "Zebra"
            }
            result(b, "issue_list_issues").toString() shouldContain "zebra task 3"
            result(a, "issue_complete_issue", "id" to a.issueKeys[0]).toString() shouldContain "ant task 2"
        }
    }

    "each person has their own allowance of new agent sessions" {
        server { a, b ->
            // Behind a proxy everyone has one address, so an address cannot be what is counted.
            val opened = mutableListOf<String>()
            while (opened.size < 121) {
                a.session = null
                if (runCatching { rpc(a, "ping", json()) }.isFailure) break
                opened += a.session!!
            }
            opened.size shouldBeLessThan 120
            opened.size shouldBeGreaterThan 100
            // Holding too many ends the one idle longest, and says so in a way a client acts on.
            a.session = opened.first()
            shouldThrow<IllegalStateException> { rpc(a, "ping", json()) }.message shouldContain "404"
            a.session = opened.last()
            rpc(a, "ping", json())
            b.session = null
            rpc(b, "ping", json())
        }
    }

    "a team whose trial is over can read its tasks with the same tools but not change them" {
        server { a, b ->
            transaction(database) {
                exec("UPDATE teams SET created_at = DATEADD('DAY', -15, created_at) WHERE id = '${a.team.id}'")
            }
            val before = snapshot(a).filterNot { "workspaces" in it }
            result(a, "issue_list_issues").toString() shouldContain "ant task 1"
            listOf(
                "issue_create_issue" to json("title" to "more"),
                "issue_complete_issue" to json("id" to a.issueKeys[0]),
                "issue_delete_issue" to json("id" to a.issueKeys[0]),
                "project_create_project" to json("name" to "Another")
            ).forEach { (tool, args) -> call(a, tool, args) shouldContain "Read-only" }
            snapshot(a).filterNot { "workspaces" in it } shouldBe before
            // The other team is unaffected.
            result(b, "issue_create_issue", "title" to "zebra more")
        }
    }

    "no tool lets one team read or change another's, by id, key, name or workspace" {
        server { a, b ->
            // Something deleted on each side, so that restoring and listing deleted have a target.
            result(b, "issue_delete_issue", "id" to b.issueKeys[2])
            val before = snapshot(b)

            val tools = Json.parseToJsonElement(rpc(a, "tools/list", json()))
                .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
            tools.map { it["name"]!!.jsonPrimitive.content } shouldContainAll listOf(
                "project_get_project", "issue_get_issue", "session_get_next_task", "issue_create_issue_hierarchy"
            )

            val victimProjects = listOf(b.projectId, b.projectKey, "Zebra Launch")
            val victimIssues = b.issueIds + b.issueKeys + listOf("ZED-4", "ZED-99")
            val own: Map<String, Any> = mapOf(
                "project" to a.projectKey, "id" to a.issueKeys[1], "title" to "mine", "name" to "mine too",
                "priority" to "high", "reason" to "because", "items" to listOf(json("title" to "item"))
            )
            val sent = victimProjects + victimIssues
            var calls = 0

            for (tool in tools) {
                val name = tool["name"]!!.jsonPrimitive.content
                val schema = tool["inputSchema"]!!.jsonObject
                val properties = schema["properties"]!!.jsonObject.keys
                val required = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                val base = required.associateWith { own[it] ?: error("$name needs a value for '$it' in this test") }

                val attempts = mutableListOf<Map<String, Any>>(base)
                for (property in properties) {
                    val values: List<Any> = when (property) {
                        "project" -> victimProjects
                        "id", "parent" -> victimIssues
                        "blockedBy", "addBlockedBy", "removeBlockedBy", "by" -> victimIssues.map { listOf(it) }
                        // Only as search terms: stored in the caller's own data they would look like leaks.
                        "text", "label", "assignee", "cursor" ->
                            if ("list" in name) listOf(SECRET_WORD) else listOf("x")
                        "name", "key" -> listOf(b.projectKey)
                        "items" -> victimIssues.flatMap {
                            listOf(
                                listOf(json("title" to "child", "parent" to it)),
                                listOf(json("title" to "waits", "blockedBy" to listOf(it)))
                            )
                        }
                        "deleted", "includeDeleted", "ready", "force" -> listOf(true)
                        else -> emptyList()
                    }
                    values.forEach { attempts += base + (property to it) }
                }

                for (arguments in attempts) {
                    val args = JsonObject(arguments.mapValues { element(it.value) })
                    // From the caller's own folder, and claiming to be in the other team's.
                    listOf(a.workspace, b.workspace, "/nowhere").forEach { workspace ->
                        assertNoLeak(call(a, name, args, workspace), sent + SECRET_WORD.takeIf {
                            args.toString().contains("\"$SECRET_WORD\"")
                        }.orEmpty(), "$name $args in $workspace")
                        calls++
                    }
                }
            }
            println("Cross-team tool calls made: $calls over ${tools.size} tools")
            snapshot(b) shouldBe before
            crossTeamLinks().shouldBeEmpty()
        }
    }

    "teams can use the same project names and keys without seeing or blocking each other" {
        server { a, b ->
            result(a, "project_create_project", "name" to "Zebra Launch", "key" to b.projectKey)["key"]!!
                .jsonPrimitive.content shouldBe b.projectKey
            result(a, "project_create_project", "name" to "Website")["key"] shouldBe
                result(b, "project_create_project", "name" to "Website")["key"]
            result(a, "issue_get_issue", "id" to a.issueKeys[0]).toString() shouldContain "ant task 1"
            call(a, "project_create_project", json("name" to "Again", "key" to b.projectKey)) shouldContain
                "already used"
        }
    }

    "metrics are for the operator's token only, never a member's" {
        server { a, _ ->
            suspend fun metrics(authorization: String?, path: String = "/metrics") = client.request(path) {
                authorization?.let { header(HttpHeaders.Authorization, it) }
            }.status
            metrics("Bearer $OPERATOR") shouldBe HttpStatusCode.OK
            metrics(null) shouldBe HttpStatusCode.NotFound
            metrics("Bearer ${a.token}") shouldBe HttpStatusCode.NotFound
            metrics("Bearer ${a.token}", "http://localhost//metrics") shouldNotBe HttpStatusCode.OK
            metrics("Bearer $OPERATOR", "/api/v1/projects") shouldBe HttpStatusCode.Unauthorized
        }
    }

    "no resource shows another team's data" {
        server { a, b ->
            val listed = Json.parseToJsonElement(rpc(a, "resources/list", json()))
                .jsonObject["result"]!!.jsonObject["resources"]!!.jsonArray
                .map { it.jsonObject["uri"]!!.jsonPrimitive.content }
            assertNoLeak(listed.toString(), emptyList(), "resources/list")
            val ids = listOf(b.projectId, b.projectKey, b.issueIds[0], b.issueKeys[0], b.session!!)
            val uris = listed.flatMap { uri -> if ("{id}" in uri) ids.map { uri.replace("{id}", it) } else listOf(uri) }
            uris.forEach { uri ->
                assertNoLeak(rpc(a, "resources/read", json("uri" to uri)), ids, "resources/read $uri")
            }
        }
    }

    "another person's MCP session id is as good as an unknown one, in the same team or another" {
        server { a, b ->
            val colleague = teammate(a, "carl")
            rpc(a, "ping", json())
            rpc(colleague, "ping", json())
            val own = colleague.session!!

            suspend fun refusal(session: String): String {
                colleague.session = session
                return shouldThrow<IllegalStateException> { rpc(colleague, "ping", json()) }.message!!
            }
            val unknown = refusal(UUID.randomUUID().toString())
            unknown shouldContain "404"
            refusal(a.session!!) shouldBe unknown
            refusal(b.session!!) shouldBe unknown

            // Nor is anybody else's id shown, in the list or by asking for it.
            colleague.session = own
            val listed = rpc(colleague, "resources/read", json("uri" to "cycletime://sessions"))
            listed shouldContain own
            listed shouldNotContain a.session!!
            listed shouldNotContain b.session!!
            rpc(colleague, "resources/read", json("uri" to "cycletime://sessions/${a.session}")) shouldNotContain
                "lastActivity"
            // The owner carries on.
            rpc(a, "ping", json())
        }
    }

    "no HTTP route shows or changes another team's data, with a token or a browser session" {
        server { a, b ->
            val before = snapshot(b)
            val browser = createClientFor(a)
            val routes = routes()
            routes.map { it.second } shouldContainAll listOf("/api/v1/projects", "/dashboard", "/mcp")

            val values = listOf(b.projectId, b.projectKey, b.issueIds[0], b.issueKeys[0], b.team.id, b.session!!)
            val body = json(
                "name" to "taken over", "title" to "taken over", "description" to "x", "type" to "TASK",
                "status" to "DONE", "projectId" to b.projectId, "parentId" to b.issueIds[0],
                "blockedBy" to listOf(b.issueIds[0])
            ).toString()
            var calls = 0
            // Sessions must survive the sweep, so the sign-out routes are tested elsewhere.
            for ((method, template) in routes.filterNot { it.second.startsWith("/sign-out") }) {
                val paths = if ('{' in template) values.map { fill(template, it) } else listOf(template)
                for (path in paths) {
                    val query = "?projectId=${b.projectId}&project=${b.projectKey}&includeDeleted=true"
                    val viaToken: suspend () -> HttpResponse = {
                        client.request(path + query) {
                            this.method = method
                            header(HttpHeaders.Authorization, "Bearer ${a.token}")
                            header("X-CycleTime-Workspace", b.workspace)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    }
                    val viaBrowser: suspend () -> HttpResponse = {
                        browser.request(path + query) {
                            this.method = method
                            header(HttpHeaders.Origin, "http://localhost")
                            header(HttpHeaders.Host, "localhost")
                            header(HttpHeaders.Accept, "text/html,application/json")
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                    }
                    // Event streams never end; the MCP stream is covered by the session test.
                    if (method == HttpMethod.Get && (path == "/mcp" || path.endsWith("/events"))) continue
                    listOf(viaToken, viaBrowser).forEach { send ->
                        assertNoLeak(send().bodyAsText(), values, "${method.value} $path")
                        calls++
                    }
                }
            }
            println("Cross-team HTTP requests made: $calls over ${routes.size} routes")
            snapshot(b) shouldBe before
            crossTeamLinks().shouldBeEmpty()
        }
    }

    "a signed-in person with no team, and a stranger, reach no product route" {
        server { a, _ ->
            val drifter = createClient { followRedirects = false }
            val cookies = browser()
            val start = cookies.request("/sign-in/github")
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=")
            cookies.request("/sign-in/callback?code=${github.codeFor("drifter")}&state=$state")
            listOf("/api/v1/projects", "/api/projects", "/mcp").forEach { path ->
                cookies.request(path).status shouldBe HttpStatusCode.Unauthorized
                drifter.request(path).status shouldBe HttpStatusCode.Unauthorized
            }
            a.team.id shouldNotContain " "
        }
    }
})

private fun fill(template: String, value: String) = template.replace(Regex("\\{[^}]*}"), value)

private fun Server.crossTeamLinks(): List<String> = transaction(database) {
    listOf(
        "SELECT i.id FROM issues i JOIN issues p ON i.parent_id = p.id " +
            "JOIN projects a ON i.project_id = a.id JOIN projects b ON p.project_id = b.id WHERE a.team_id <> b.team_id",
        "SELECT d.id FROM issue_dependencies d JOIN issues x ON d.blocker_id = x.id " +
            "JOIN issues y ON d.blocked_id = y.id JOIN projects a ON x.project_id = a.id " +
            "JOIN projects b ON y.project_id = b.id WHERE a.team_id <> b.team_id",
        "SELECT id FROM projects WHERE team_id IS NULL",
        "SELECT id FROM issues WHERE project_id IS NULL"
    ).flatMap { sql ->
        exec(sql) { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }.orEmpty()
    }
}
