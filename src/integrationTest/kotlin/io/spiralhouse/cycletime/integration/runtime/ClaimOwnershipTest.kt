package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import java.nio.file.Files
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction

private const val AGENT = "agent-of-alice"

/** Two people in one team; one knows the other's session id. */
private class SharedTeam(private val builder: ApplicationTestBuilder) {
    lateinit var database: Database
    private lateinit var team: TeamServer
    private val github = FakeGitHub()
    lateinit var alice: String
    lateinit var bob: String

    suspend fun start() {
        builder.environment {
            config = MapApplicationConfig(
                "database.url" to
                    "jdbc:h2:mem:claims-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "database.driver" to "org.h2.Driver"
            )
        }
        builder.application {
            attributes.put(TeamServerFactory) { db, time ->
                database = db
                val config = TeamModeConfig("http://localhost", "s".repeat(32), "id", "secret", setOf("*"))
                TeamServer(config, db, time, github).also { team = it }
            }
            val home = Files.createTempDirectory("claims-home").toString()
            val settings = RuntimeSettings.fromEnvironment(
                mapOf("CYCLETIME_MODE" to "team", "CYCLETIME_HOME" to home)
            )
            module(ServerContext(settings, Security(RunMode.TEAM)))
        }
        builder.startApplication()

        val first = team.accounts.signIn(GitHubUser("alice".hashCode().toLong(), "alice"))
        val second = team.accounts.signIn(GitHubUser(2, "bob"))
        val shared = team.accounts.createTeam(first.id, "Shared")
        val (_, invitation) = team.accounts.invite(first.id, shared.id, Role.MEMBER)
        team.accounts.acceptInvitation(second.id, invitation)
        alice = team.credentials.createToken(first.id, shared.id, "a", 1).second
        bob = team.credentials.createToken(second.id, shared.id, "b", 1).second
    }

    suspend fun post(token: String, path: String, body: String, headers: Map<String, String>): Pair<String, String?> {
        val response = builder.client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json")
            header("X-CycleTime-Workspace", "/work/shared")
            headers.forEach { (name, value) -> header(name, value) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return response.bodyAsText() to response.headers["Mcp-Session-Id"]
    }

    suspend fun tool(token: String, name: String, arguments: String, headers: Map<String, String>): String {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$arguments}}"""
        val (reply, _) = post(token, "/mcp", body, headers)
        val result = Json.parseToJsonElement(reply).jsonObject.getValue("result").jsonObject
        return result.getValue("content").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content
    }

    suspend fun hello(token: String): String {
        val initialize = """{"jsonrpc":"2.0","id":0,"method":"initialize","params":{}}"""
        return post(token, "/mcp", initialize, emptyMap()).second.shouldNotBeNull()
    }

    /** Whether the server still knows the session. */
    suspend fun knows(token: String, session: String): Boolean = builder.client.post("/mcp") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HttpHeaders.Accept, "application/json")
        header("Mcp-Session-Id", session)
        contentType(ContentType.Application.Json)
        setBody("""{"jsonrpc":"2.0","id":3,"method":"ping"}""")
    }.status != HttpStatusCode.NotFound

    /** Alice's agent, over plain HTTP, plans two tasks and starts the first. */
    suspend fun aliceStarts(): String {
        val session = hello(alice)
        val headers = mapOf("Mcp-Session-Id" to session)
        tool(alice, "project_create_project", """{"name":"Shared work","key":"SW"}""", headers)
        tool(alice, "issue_create_issue", """{"title":"First"}""", headers)
        tool(alice, "issue_create_issue", """{"title":"Second"}""", headers)
        tool(alice, "issue_start_issue", """{"id":"SW-1"}""", headers)
        return session
    }

    suspend fun next(token: String, session: String): JsonObject =
        answer(token, session, "session_get_next_task", """{"project":"SW"}""")

    suspend fun answer(token: String, session: String, name: String, arguments: String): JsonObject =
        Json.parseToJsonElement(tool(token, name, arguments, mapOf("Mcp-Session-Id" to session))).jsonObject

    /** The sessions written down in the database under this id. */
    fun stored(session: String): Int = transaction(database) {
        exec("SELECT COUNT(*) FROM session_states WHERE session_key = '$session'") { rows ->
            rows.next()
            rows.getInt(1)
        }!!
    }

    suspend fun aliceSignsOutEverywhere() {
        val browser = builder.createClient {
            install(HttpCookies) { storage = AcceptAllCookiesStorage() }
            followRedirects = false
        }
        val start = browser.get("/sign-in/github")
        val state = Url(start.headers[HttpHeaders.Location]!!).parameters["state"]!!
        browser.get("/sign-in/callback?code=${github.codeFor("alice")}&state=$state")
        val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(browser.get("/account").bodyAsText())!!
        browser.submitForm("/sign-out-everywhere", parameters { append("csrf", csrf.groupValues[1]) })
    }

    fun claim(): String? = transaction(database) {
        exec("SELECT claimed_by FROM issues WHERE claimed_by IS NOT NULL") { rows ->
            if (rows.next()) rows.getString(1) else null
        }
    }

    /** Alice's agent plans one task and is offered it, which claims it. */
    suspend fun aliceClaims(headers: Map<String, String>): String {
        val project = Json.parseToJsonElement(
            tool(alice, "project_create_project", """{"name":"Shared work","key":"SW"}""", headers)
        ).jsonObject.getValue("id").jsonPrimitive.content
        tool(alice, "issue_create_issue", """{"title":"Only task"}""", headers)
        tool(alice, "session_get_next_task", """{"project":"$project"}""", headers)
        return claim().shouldNotBeNull()
    }

    suspend fun bobEnds(headers: Map<String, String>) {
        post(bob, "/api/session/release", "", headers)
        post(bob, "/mcp", """{"jsonrpc":"2.0","id":2,"method":"notifications/cycletime/session_end"}""", headers)
    }
}

class ClaimOwnershipTest : StringSpec({
    "a teammate who names another's client session cannot end that session's claim" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val headers = mapOf("X-CycleTime-Client-Session" to AGENT)
            val held = team.aliceClaims(headers)

            team.bobEnds(headers)

            team.claim() shouldBe held
        }
    }

    "nor by naming another's MCP session, when that is what holds the claim" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val initialize = """{"jsonrpc":"2.0","id":0,"method":"initialize","params":{}}"""
            val session = team.post(team.alice, "/mcp", initialize, emptyMap()).second.shouldNotBeNull()
            val headers = mapOf("Mcp-Session-Id" to session)
            val held = team.aliceClaims(headers)

            team.bobEnds(headers)
            team.bobEnds(mapOf("X-CycleTime-Client-Session" to session))

            team.claim() shouldBe held
        }
    }

    "a person can still end their own MCP session, when that is what holds the claim" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val headers = mapOf("Mcp-Session-Id" to team.hello(team.alice))
            team.aliceClaims(headers)

            team.post(
                team.alice, "/mcp", """{"jsonrpc":"2.0","id":2,"method":"notifications/cycletime/session_end"}""", headers
            )

            team.claim() shouldBe null
        }
    }

    "a person can still end their own" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val headers = mapOf("X-CycleTime-Client-Session" to AGENT)
            team.aliceClaims(headers)

            team.post(team.alice, "/api/session/release", "", headers)

            team.claim() shouldBe null
        }
    }

    "what a session the server ended had started is offered back to its person first, not to others" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val old = team.aliceStarts()

            // One more than a person may hold: the one idle longest, the first, is ended.
            repeat(100) { team.hello(team.alice) }
            val latest = team.hello(team.alice)

            team.knows(team.alice, old) shouldBe false
            team.next(team.bob, team.hello(team.bob)).offered() shouldBe "SW-2"
            val again = team.next(team.alice, latest)
            again.offered() shouldBe "SW-1"
            again.text("why").shouldNotBeNull() shouldContain "interrupted"
        }
    }

    "signing out everywhere ends the person's agent sessions and keeps their work for them" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val old = team.aliceStarts()
            team.stored(old) shouldBe 1

            team.aliceSignsOutEverywhere()

            team.knows(team.alice, old) shouldBe false
            team.stored(old) shouldBe 0
            team.next(team.bob, team.hello(team.bob)).offered() shouldBe "SW-2"
            team.next(team.alice, team.hello(team.alice)).offered() shouldBe "SW-1"
        }
    }

    "a person's next session takes over what an earlier one still holds" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val old = team.aliceStarts()
            val latest = team.hello(team.alice)
            val first = """{"id":"SW-1"}"""

            val told = team.next(team.alice, latest)
            told.offered() shouldBe "SW-2"
            told.text("resume").shouldNotBeNull() shouldContain "SW-1"
            team.answer(team.alice, latest, "issue_start_issue", first).text("takenOver").shouldNotBeNull()
            team.answer(team.alice, latest, "issue_complete_issue", first).text("done") shouldBe "SW-1"
            team.tool(team.alice, "issue_complete_issue", first, mapOf("Mcp-Session-Id" to old))
                .shouldContain("took it over")
        }
    }
})

private fun JsonObject.text(field: String): String? = get(field)?.jsonPrimitive?.content

/** The key of the task that the answer says to do next. */
private fun JsonObject.offered(): String? = get("task")?.jsonObject?.text("key")
