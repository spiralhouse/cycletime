package io.spiralhouse.cycletime.integration.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parametersOf
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.withContext
import java.nio.file.Files

/** Two teams, red and blue, that both have a project SAME with one task. Ann is in both, Bob only in blue. */
private class TwoTeams(val application: Application, val client: HttpClient, val teams: TeamServer) {
    val issues: IssueApplicationService by application.dependencies
    val projects: ProjectApplicationService by application.dependencies
    lateinit var redTask: IssueDto
    lateinit var blueTask: IssueDto

    suspend fun prepare() {
        val ann = teams.accounts.signIn(GitHubUser(1, "ann")).id
        val bob = teams.accounts.signIn(GitHubUser(2, "bob")).id
        redTask = task(ann, teams.accounts.createTeam(ann, "Red").id, "Red secret")
        blueTask = task(bob, teams.accounts.createTeam(bob, "Blue").id, "Blue work")
    }

    private suspend fun task(user: String, team: String, title: String) =
        withContext(RequestContext(Principal(user, user, setOf(team), isLocalOwner = false), clientSession = "agent")) {
            members[title.substringBefore(" ").lowercase()] = Principal(user, user, setOf(team), isLocalOwner = false)
            val project = projects.createProject(CreateProjectCommand(name = title, description = null, key = "SAME"))
            issues.createIssue(CreateIssueCommand(title, type = IssueType.STORY, projectId = project.id))
        }

    val members = mutableMapOf<String, Principal>()

    suspend fun status(owner: String, issue: IssueDto) =
        withContext(RequestContext(members.getValue(owner))) { issues.getIssue(issue.id)!!.status }

    suspend fun page(user: String, path: String): HttpResponse = client.get(path) { header("X-User", user) }

    suspend fun move(user: String, path: String, issue: IssueDto): HttpResponse = client.submitForm(
        path,
        parametersOf(
            "issue" to listOf(issue.id.value), "from" to listOf("backlog"), "status" to listOf("in_progress")
        )
    ) {
        header("X-User", user)
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Origin, "http://localhost")
    }
}

private fun twoTeams(test: suspend TwoTeams.() -> Unit) = testApplication {
    lateinit var teams: TeamServer
    lateinit var app: Application
    val members = mutableMapOf<String, Principal>()
    val security = Security(RunMode.TEAM)
    security.addAuthenticator { call ->
        val red = members["red"]
        val blue = members["blue"]
        when (call.request.headers["X-User"]) {
            "ann" -> red!!.copy(teamIds = red.teamIds + blue!!.teamIds)
            "bob" -> blue
            else -> null
        }?.let { Authenticated(it, ambient = true) }
    }
    application {
        app = this
        attributes.put(TeamServerFactory) { database, time ->
            val config = TeamModeConfig(BASE, "s".repeat(32), "id", "secret", teamCreators = setOf("*"))
            TeamServer(config, database, time, FakeGitHub()).also { teams = it }
        }
        val settings = RuntimeSettings.fromEnvironment(home = DataHome(Files.createTempDirectory("ct-teams")))
            .copy(databaseUrl = inMemoryDatabase(), mode = RunMode.TEAM)
        module(ServerContext(settings, security))
    }
    startApplication()
    val server = TwoTeams(app, createClient { followRedirects = false }, teams)
    server.prepare()
    members.putAll(server.members)
    server.test()
}

class TeamDashboardTest : StringSpec({

    "a team's pages show nothing of another team, and its tasks cannot be moved" {
        twoTeams {
            val red = redTask.projectId!!.value
            for (path in listOf(
                "/dashboard", "/dashboard?q=secret", "/dashboard/projects/SAME", "/dashboard/projects/SAME/board",
                "/dashboard/projects/SAME/issues", "/dashboard/issues/SAME-1"
            )) {
                page("bob", path).bodyAsText() shouldNotContain "Red secret"
            }
            for (path in listOf(
                "/dashboard/projects/$red", "/dashboard/projects/$red/board", "/dashboard/projects/$red/issues",
                "/dashboard/issues/${redTask.id.value}"
            )) {
                page("bob", path).status shouldBe HttpStatusCode.NotFound
            }
            move("bob", "/dashboard/issues/${redTask.id.value}", redTask).status shouldBe HttpStatusCode.NotFound
            move("bob", "/dashboard/projects/SAME/board", redTask).status shouldBe HttpStatusCode.NotFound
            status("red", redTask) shouldBe IssueStatus.BACKLOG
        }
    }

    "someone in two teams with the same project key moves the task they pressed" {
        twoTeams {
            for (task in listOf(redTask, blueTask)) {
                val board = "/dashboard/projects/${task.projectId!!.value}/board"
                page("ann", board).bodyAsText() shouldContain "value=\"${task.id.value}\""
                move("ann", board, task).status shouldBe HttpStatusCode.Found
            }
            status("red", redTask) shouldBe IssueStatus.IN_PROGRESS
            status("blue", blueTask) shouldBe IssueStatus.IN_PROGRESS
        }
    }

    "the project list counts each team's own tasks" {
        twoTeams {
            page("bob", "/dashboard").bodyAsText().let {
                it shouldContain "1 project"
                it shouldContain "0 of 1 task"
            }
            page("ann", "/dashboard").bodyAsText() shouldContain "2 projects"
        }
    }
})
