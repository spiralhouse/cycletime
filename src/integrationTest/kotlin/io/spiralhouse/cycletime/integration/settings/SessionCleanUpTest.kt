package io.spiralhouse.cycletime.integration.settings

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.Team
import io.spiralhouse.cycletime.accounts.tenancy.asTeam
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.infrastructure.database.ClientSessionsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.SessionStatesTable
import io.spiralhouse.cycletime.infrastructure.presence.CLIENT_SESSION_HEADER
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.security.securityServer
import io.spiralhouse.cycletime.settings.RetentionJob
import io.spiralhouse.cycletime.settings.SessionUseMigration
import io.spiralhouse.cycletime.settings.SharedOwner
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.insert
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

/** Uses a tool in the open [session], as the agent that calls itself [name]. */
private suspend fun HttpClient.use(tool: String, session: String, token: String, name: String, arguments: String = "{}") {
    val answer = post("/mcp") {
        header(HttpHeaders.Host, "localhost:3000")
        bearerAuth(token)
        header(SESSION, session)
        header(CLIENT_SESSION_HEADER, name)
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""")
    }.bodyAsText()
    answer shouldContain "result"
    answer shouldNotContain "\"isError\":true"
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
        RetentionJob(application.settingsService(), retention, application.sessions(), application.workspaces())
            .run { owners.toList() }

    /** Notes that the agent sessions [names] were last heard from [days] ago. */
    fun heard(vararg names: String, days: Int) = transaction(database) {
        for (name in names) {
            ClientSessionsTable.insert {
                it[id] = name
                it[lastSeenAt] = Clock.System.now() - days.days
            }
        }
    }

    fun holder(title: String): String? = transaction(database) {
        IssuesTable.selectAll().where { IssuesTable.title eq title }.single()[IssuesTable.claimedBy]
    }

    fun remembered(): List<String> = transaction(database) {
        ClientSessionsTable.selectAll().map { it[ClientSessionsTable.id] }
    }

    /** Lets the agent session [name] hold the task [title], however long ago it took it. */
    fun hold(title: String, name: String) = transaction(database) {
        IssuesTable.update({ IssuesTable.title eq title }) { it[claimedBy] = name } shouldBe 1
    }
}

private suspend fun Application.task(title: String) {
    val projects: ProjectApplicationService by dependencies
    val issues: IssueApplicationService by dependencies
    val project = projects.createProject(CreateProjectCommand(name = "Work", description = null, key = "WORK"))
    issues.createIssue(CreateIssueCommand(title, type = IssueType.STORY, projectId = project.id))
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

    "what is known of agents silent for a week is forgotten, unless they hold a task" {
        dashboardServer(cleanUpAtStart = false) {
            val sessions = Sessions(application)
            application.task("Held")
            sessions.hold("Held", "holder")
            sessions.heard("holder", days = 30)
            sessions.heard("silent", days = 8)
            sessions.heard("recent", days = 6)

            sessions.cleanUp(SharedOwner.Local)

            sessions.remembered() shouldContainExactlyInAnyOrder listOf("holder", "recent")
        }
    }

    "a server of one's own remembers a thousand agents, and those that hold a task" {
        dashboardServer(cleanUpAtStart = false) {
            val sessions = Sessions(application)
            suspend fun work(name: String) = asAgent(name) { application.workspaces().touch() }
            application.task("Held")
            sessions.hold("Held", "holder")
            sessions.heard("holder", days = 30)
            sessions.heard("silent", days = 20)
            // Ahead of the clock, so that the newcomers are the ones heard from longest ago
            sessions.heard(*Array(997) { "agent-$it" }, days = -1)

            work("first")
            sessions.remembered().size shouldBe 1_000
            work("second")
            sessions.remembered().let {
                it.size shouldBe 1_000
                it shouldContainAll listOf("holder", "first", "second")
                it shouldNotContain "silent"
            }

            // Whoever is known already is not a reason to count
            sessions.heard("extra", days = 30)
            work("second")
            sessions.remembered() shouldContain "extra"
        }
    }

    "a flood of invented agents pushes out nobody else's, and no agent that holds a task" {
        securityServer(cleanUpAtStart = false) {
            val ann = user("ann")
            val bob = user("bob")
            val red = team.accounts.createTeam(ann.id, "Red")
            val blue = team.accounts.createTeam(ann.id, "Blue")
            team.accounts.acceptInvitation(bob.id, team.accounts.invite(ann.id, red.id, Role.MEMBER).second)
            asTeam(red.id, "test") { application.task("Held") }
            val sessions = Sessions(application)
            suspend fun works(token: String, name: String) =
                client.use("project_list_projects", client.open(token), token, name)
            works(token(bob, red), "bobs")
            works(token(ann, blue), "elsewhere")
            val others = sessions.remembered()
            others.size shouldBe 2

            val token = token(ann, red)
            val session = client.open(token)
            client.use("issue_start_issue", session, token, "holder", """{"id":"WORK-1"}""")
            val holder = sessions.holder("Held")!!
            client.use("project_list_projects", session, token, "silent")
            val silent = (sessions.remembered() - others.toSet() - "${red.id}/$holder").single()
            repeat(250) { client.use("project_list_projects", session, token, "invented-$it") }

            sessions.remembered().let {
                it.size shouldBe 202
                it shouldContainAll others + "${red.id}/$holder"
                it shouldNotContain silent
            }
            sessions.holder("Held") shouldBe holder
        }
    }

    "on a team server each clean-up forgets silent agents of its own team only" {
        securityServer(cleanUpAtStart = false) {
            val red = team.accounts.createTeam(user("ann").id, "Red")
            val blue = team.accounts.createTeam(user("bob").id, "Blue")
            asTeam(red.id, "test") { application.task("Red's") }
            asTeam(blue.id, "test") { application.task("Blue's") }
            val sessions = Sessions(application)
            sessions.hold("Red's", "ann|1")
            sessions.hold("Blue's", "ann|2")
            for (known in listOf("ann|1", "ann|2")) {
                sessions.heard("${red.id}/$known", days = 30)
                sessions.heard("${blue.id}/$known", days = 30)
            }

            sessions.cleanUp(red.owner())
            // Holding a task of the other team does not count
            sessions.remembered() shouldContainExactlyInAnyOrder
                listOf("${red.id}/ann|1", "${blue.id}/ann|1", "${blue.id}/ann|2")

            // A team whose trial has ended is cleaned up as well
            sessions.endTrials()
            sessions.cleanUp(red.owner(), blue.owner())
            sessions.remembered() shouldContainExactlyInAnyOrder listOf("${red.id}/ann|1", "${blue.id}/ann|2")
        }
    }
})

private fun Team.owner() = SharedOwner.Team(id, name)
