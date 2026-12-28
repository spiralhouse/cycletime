package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.util.UUID

private const val AGENT = "agent-of-alice"

/** Two people in one team; one knows the other's session id. */
private class SharedTeam(private val builder: ApplicationTestBuilder) {
    lateinit var database: Database
    private lateinit var team: TeamServer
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
                TeamServer(config, db, time, FakeGitHub()).also { team = it }
            }
            val home = Files.createTempDirectory("claims-home").toString()
            val settings = RuntimeSettings.fromEnvironment(
                mapOf("CYCLETIME_MODE" to "team", "CYCLETIME_HOME" to home)
            )
            module(ServerContext(settings, Security(RunMode.TEAM)))
        }
        builder.startApplication()

        val first = team.accounts.signIn(GitHubUser(1, "alice"))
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

    "a person can still end their own" {
        testApplication {
            val team = SharedTeam(this).apply { start() }
            val headers = mapOf("X-CycleTime-Client-Session" to AGENT)
            team.aliceClaims(headers)

            team.post(team.alice, "/api/session/release", "", headers)

            team.claim() shouldBe null
        }
    }
})
