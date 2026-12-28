package io.spiralhouse.cycletime.integration.settings

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.accounts.Team
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.infrastructure.database.SessionStatesTable
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.security.securityServer
import io.spiralhouse.cycletime.settings.RetentionJob
import io.spiralhouse.cycletime.settings.SessionUseMigration
import io.spiralhouse.cycletime.settings.SharedOwner
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

private const val SESSION = "Mcp-Session-Id"

/** What an agent sends: opens a session, or uses the one it has. */
private suspend fun HttpClient.agent(session: String? = null, token: String? = null): HttpResponse = post("/mcp") {
    header(HttpHeaders.Host, "localhost:3000")
    header(HttpHeaders.Origin, "http://localhost:3000")
    token?.let { bearerAuth(it) }
    session?.let { header(SESSION, it) }
    accept(ContentType.Application.Json)
    contentType(ContentType.Application.Json)
    setBody("""{"jsonrpc":"2.0","id":1,"method":"${if (session == null) "initialize" else "ping"}","params":{}}""")
}

private suspend fun HttpClient.open(token: String? = null): String = agent(token = token).headers[SESSION]!!

private class Sessions(private val application: Application) {
    private val database: Database by application.dependencies
    private val retention: DataRetentionService by application.dependencies

    fun left(): List<String> = transaction(database) {
        SessionStatesTable.selectAll().map { it[SessionStatesTable.sessionKey] }
    }

    fun lastUsed(session: String) = transaction(database) {
        SessionStatesTable.selectAll().where { SessionStatesTable.sessionKey eq session }
            .single()[SessionStatesTable.lastActivity]
    }

    fun age(days: Int) = transaction(database) {
        SessionStatesTable.update { it[lastActivity] = Clock.System.now() - days.days }
        Unit
    }

    fun endTrials() = transaction(database) {
        exec("UPDATE teams SET created_at = TIMESTAMP '2020-01-01 00:00:00'")
    }

    fun update() = transaction(database) { SessionUseMigration.apply(this) }

    suspend fun cleanUp(vararg owners: SharedOwner) =
        RetentionJob(application.settingsService(), retention, application.sessions()).run { owners.toList() }
}

class SessionCleanUpTest : StringSpec({

    "a session opened long ago stays as long as it is used, and one unused for a week goes" {
        dashboardServer(cleanUpAtStart = false) {
            val sessions = Sessions(application)
            val used = browser.open()
            val unused = browser.open()
            sessions.age(8)
            browser.agent(used).status shouldBe HttpStatusCode.OK

            sessions.cleanUp(SharedOwner.Local)

            sessions.left() shouldContainExactlyInAnyOrder listOf(used)
            browser.agent(used).status shouldBe HttpStatusCode.OK
            browser.agent(unused).status shouldNotBe HttpStatusCode.OK
        }
    }

    "a session unused for less than a week stays, and use is not written down on every request" {
        dashboardServer(cleanUpAtStart = false) {
            val sessions = Sessions(application)
            val session = browser.open()
            sessions.age(6)
            sessions.cleanUp(SharedOwner.Local)
            sessions.left() shouldBe listOf(session)

            browser.agent(session).status shouldBe HttpStatusCode.OK
            val noted = sessions.lastUsed(session)
            (Clock.System.now() - noted < 1.hours) shouldBe true
            browser.agent(session).status shouldBe HttpStatusCode.OK
            sessions.lastUsed(session) shouldBe noted
        }
    }

    "sessions from before use was noted count as used at the update" {
        dashboardServer(cleanUpAtStart = false) {
            val sessions = Sessions(application)
            val session = browser.open()
            sessions.age(100)
            sessions.update()
            sessions.cleanUp(SharedOwner.Local)
            sessions.left() shouldBe listOf(session)
        }
    }

    "on a team server each clean-up ends unused sessions of its own team only" {
        securityServer(cleanUpAtStart = false) {
            val ann = user("ann")
            val red = team.accounts.createTeam(ann.id, "Red")
            val blue = team.accounts.createTeam(user("bob").id, "Blue")
            val sessions = Sessions(application)
            val annsToken = token(ann, red)
            val used = client.open(annsToken)
            val unused = client.open(annsToken)
            val other = client.open(token(user("bob"), blue))
            sessions.age(8)
            client.agent(used, annsToken).status shouldBe HttpStatusCode.OK

            sessions.cleanUp(red.owner())
            sessions.left() shouldContainExactlyInAnyOrder listOf(used, other)
            client.agent(unused, annsToken).status shouldNotBe HttpStatusCode.OK
            client.agent(used, annsToken).status shouldBe HttpStatusCode.OK

            sessions.cleanUp(red.owner(), blue.owner())
            sessions.left() shouldBe listOf(used)

            // A team whose trial has ended may still read, so noting its use must not fail
            sessions.endTrials()
            sessions.age(6)
            client.agent(used, annsToken).status shouldBe HttpStatusCode.OK
        }
    }
})

private fun Team.owner() = SharedOwner.Team(id, name)
