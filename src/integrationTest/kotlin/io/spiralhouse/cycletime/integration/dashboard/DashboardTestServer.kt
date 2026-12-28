package io.spiralhouse.cycletime.integration.dashboard

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.parametersOf
import io.ktor.server.application.Application
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.dto.ProjectDto
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The real local application as a browser with the dashboard cookie meets it. */
class DashboardServer(val application: Application, val browser: HttpClient, val home: DataHome) {
    val issues: IssueApplicationService by application.dependencies
    val projects: ProjectApplicationService by application.dependencies

    /** Does what an agent in session [session] would do. */
    suspend fun <T> asAgent(session: String = "agent-1", block: suspend () -> T): T =
        withContext(RequestContext(Principal.local, clientSession = session)) { block() }

    suspend fun project(name: String = "Alpha", key: String = "ALPHA"): ProjectDto =
        asAgent { projects.createProject(CreateProjectCommand(name = name, description = null, key = key)) }

    suspend fun story(project: ProjectDto, title: String, change: (CreateIssueCommand) -> CreateIssueCommand = { it }): IssueDto =
        asAgent { issues.createIssue(change(CreateIssueCommand(title, type = IssueType.STORY, projectId = project.id))) }

    /** Submits a form as one of our own pages would. */
    suspend fun submit(path: String, vararg fields: Pair<String, String>, htmx: Boolean = false): HttpResponse =
        browser.submitForm(path, parametersOf(*fields.map { it.first to listOf(it.second) }.toTypedArray())) {
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Origin, "http://localhost")
            if (htmx) header("HX-Request", "true")
        }
}

fun inMemoryDatabase() =
    "jdbc:h2:mem:dash_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

/** Without [cleanUpAtStart] nothing is purged but what the test purges, whatever its age. */
fun dashboardServer(
    database: String = inMemoryDatabase(),
    folder: Path = Files.createTempDirectory("ct-dashboard"),
    cleanUpAtStart: Boolean = true,
    test: suspend DashboardServer.() -> Unit
) = testApplication {
    val home = DataHome(folder)
    val security = Security(RunMode.LOCAL)
    // Ambient, like the cookie: a write must also show that it comes from our own page.
    security.addAuthenticator { call ->
        Authenticated(Principal.local, ambient = true).takeIf { call.request.headers["X-Signed-Out"] == null }
    }
    val settings = RuntimeSettings.fromEnvironment(home = home).copy(databaseUrl = database, mode = RunMode.LOCAL)
    environment { config = MapApplicationConfig("retention.enableAutoPurge" to "$cleanUpAtStart") }
    application { module(ServerContext(settings, security)) }
    startApplication()
    DashboardServer(application, createClient { followRedirects = false }, home).test()
}
