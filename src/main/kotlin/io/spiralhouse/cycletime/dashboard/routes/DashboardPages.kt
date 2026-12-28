package io.spiralhouse.cycletime.dashboard.routes

import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.spiralhouse.cycletime.api.routes.common.service
import io.spiralhouse.cycletime.application.exceptions.StatusChangeRefusedException
import io.spiralhouse.cycletime.application.exceptions.ValidationException
import io.spiralhouse.cycletime.application.services.DashboardApplicationService
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.dashboard.views.DEFAULT_PAGE_SIZE
import io.spiralhouse.cycletime.dashboard.views.PAGE_SIZES
import io.spiralhouse.cycletime.dashboard.views.Paging
import io.spiralhouse.cycletime.dashboard.views.Tab
import io.spiralhouse.cycletime.dashboard.views.issueDetails
import io.spiralhouse.cycletime.dashboard.views.issueFilters
import io.spiralhouse.cycletime.dashboard.views.issueList
import io.spiralhouse.cycletime.dashboard.views.issuePath
import io.spiralhouse.cycletime.dashboard.views.label
import io.spiralhouse.cycletime.dashboard.views.overview
import io.spiralhouse.cycletime.dashboard.views.projectBoard
import io.spiralhouse.cycletime.dashboard.views.projectList
import io.spiralhouse.cycletime.dashboard.views.projectPath
import io.spiralhouse.cycletime.dashboard.views.projectSearch
import io.spiralhouse.cycletime.dashboard.views.projectTabs
import io.spiralhouse.cycletime.dashboard.views.takeOverForm
import io.spiralhouse.cycletime.domain.exceptions.DomainException
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueSort
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import io.spiralhouse.cycletime.web.Crumb
import io.spiralhouse.cycletime.web.Live
import io.spiralhouse.cycletime.accounts.tenancy.TeamReadOnlyException
import io.spiralhouse.cycletime.web.Page
import io.spiralhouse.cycletime.web.Section
import io.spiralhouse.cycletime.web.getPage
import io.spiralhouse.cycletime.web.isPartial
import io.spiralhouse.cycletime.web.messages
import io.spiralhouse.cycletime.web.postPage
import io.spiralhouse.cycletime.web.respondMissing
import io.spiralhouse.cycletime.web.respondPage
import io.spiralhouse.cycletime.web.signedInName
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.p

private const val SIZE_COOKIE = "ct_page_size"
private const val YEAR_SECONDS = 365 * 24 * 60 * 60
private const val MAX_PAGE = 1_000_000

/** The pages people use. Each shows its data once with the page, then keeps the live part current. */
fun Route.dashboardPages() {
    getPage("/dashboard") {
        val text = call.request.queryParameters.text("q")
        val size = call.pageSize()
        val number = call.pageNumber()
        var projects = call.dashboard.projects(text, (number - 1) * size, size)
        var shown = number
        if (projects.items.isEmpty() && projects.total > 0) {
            shown = (projects.total - 1) / size + 1
            projects = call.dashboard.projects(text, (shown - 1) * size, size)
        }
        val now = call.now()
        val live = Live.of(call) { projectList(projects, Paging((shown - 1) * size, size, projects.total), text, now) }
        call.respondWith(live, Frame("Projects")) {
            if (projects.total > PAGE_SIZES.first() || text != null) projectSearch(text)
        }
    }

    getPage("/dashboard/projects/{project}") {
        val project = call.project() ?: return@getPage call.respondMissing("project")
        val view = call.dashboard.overview(project)
        val now = call.now()
        call.respondWith(Live.of(call) { overview(view, now) }, projectFrame(project)) {
            projectTabs(project, Tab.OVERVIEW)
        }
    }

    getPage("/dashboard/projects/{project}/issues") {
        val project = call.project() ?: return@getPage call.respondMissing("project")
        val size = call.pageSize()
        val query = call.request.queryParameters.issueQuery(project, (call.pageNumber() - 1) * size, size)
        val list = call.dashboard.issues(project, query)
        val now = call.now()
        call.respondWith(Live.of(call) { issueList(list, now) }, projectFrame(project)) {
            projectTabs(project, Tab.ISSUES)
            issueFilters(list)
        }
    }

    getPage("/dashboard/projects/{project}/board") {
        val project = call.project() ?: return@getPage call.respondMissing("project")
        call.respondBoard(project)
    }

    postPage("/dashboard/projects/{project}/board") {
        val project = call.project() ?: return@postPage call.respondMissing("project")
        val form = call.receiveParameters()
        val issue = call.issueId(form["issue"].orEmpty()) ?: return@postPage call.respondMissing("issue")
        val outcome = call.move(issue, form, "${projectPath(project)}/board")
        if (outcome.done && !call.isPartial) return@postPage call.respondRedirect("${projectPath(project)}/board")
        call.respondBoard(project, outcome)
    }

    getPage("/dashboard/issues/{issue}") {
        val id = call.issueId(call.parameters["issue"].orEmpty()) ?: return@getPage call.respondMissing("issue")
        call.respondIssue(id)
    }

    postPage("/dashboard/issues/{issue}") {
        val ref = call.parameters["issue"].orEmpty()
        val id = call.issueId(ref) ?: return@postPage call.respondMissing("issue")
        val outcome = call.move(id, call.receiveParameters(), issuePath(id))
        if (outcome.done && !call.isPartial) return@postPage call.respondRedirect(issuePath(id))
        call.respondIssue(id, outcome)
    }
}

/** What became of a requested move, in words. */
private class Outcome(val done: Boolean, val message: String, val takeOver: FlowContent.() -> Unit = {})

private class Frame(
    val heading: String,
    val breadcrumb: List<Crumb> = emptyList(),
    val wide: Boolean = false,
    /** Lets a wide live part scroll sideways by itself, keeping its place when it is replaced. */
    val scrolls: Boolean = false
)

private fun projectFrame(project: Project, wide: Boolean = false) =
    Frame(project.name, listOf(Crumb("Projects", "/dashboard")), wide, scrolls = wide)

private suspend fun ApplicationCall.respondWith(
    live: Live,
    frame: Frame,
    outcome: Outcome? = null,
    above: FlowContent.() -> Unit = {}
) {
    val status = if (outcome == null || outcome.done) HttpStatusCode.OK else HttpStatusCode.Conflict
    val takeOver = outcome?.takeOver ?: {}
    if (isPartial) return live.respondPart(this, status, outcome?.message, takeOver)
    val page = Page(frame.heading, signedInName, Section.PROJECTS, frame.breadcrumb, frame.wide, scripted = true) {
        above()
        messages(outcome?.message, warn = status != HttpStatusCode.OK, takeOver)
        if (frame.scrolls) div("board-scroll") { live.render(this) } else live.render(this)
    }
    respondPage(page, status)
}

private suspend fun ApplicationCall.respondBoard(project: Project, outcome: Outcome? = null) {
    val view = dashboard.board(project)
    val live = Live.of(this, "${projectPath(project)}/board") { projectBoard(view) }
    respondWith(live, projectFrame(project, wide = true), outcome) {
        projectTabs(project, Tab.BOARD)
        p("hint") {
            +"Drag a card to another column, or use its Move menu. The board follows your agents by itself. "
            if (view.canceled > 0) {
                a(href = "${projectPath(project)}/issues?status=canceled") { +"Canceled tasks: ${view.canceled}" }
            }
        }
    }
}

private suspend fun ApplicationCall.respondIssue(id: IssueId, outcome: Outcome? = null) {
    val view = dashboard.issue(id) ?: return respondMissing("issue")
    val key = view.board.key(view.issue)
    val now = now()
    val project = view.project
    val crumbs = listOf(Crumb("Projects", "/dashboard")) +
        listOfNotNull(project?.let { Crumb(it.name, projectPath(it)) })
    val from = request.queryParameters["from"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    val live = Live.of(this, issuePath(id)) { issueDetails(view, now, from) }
    respondWith(live, Frame("$key ${view.issue.title}", crumbs), outcome)
}

/** Makes the move that [form] asks for. [action] is where a form on this page is sent. */
private suspend fun ApplicationCall.move(id: IssueId, form: Parameters, action: String): Outcome {
    val from = form.status("from")
    val to = form.status("status")
    if (from == null || to == null) return Outcome(false, "Nothing was changed: the request named no valid status.")
    return try {
        // A blank reason is no take-over: the move is refused again and the question asked again.
        dashboard.move(id, from, to, form.text("reason")?.takeIf { form.text("force") == "true" })
        Outcome(true, "Moved to ${to.label.lowercase()}.")
    } catch (e: StatusChangeRefusedException) {
        if (e.onlyHeld) Outcome(false, e.summary) { takeOverForm(id, from, to, action) }
        else Outcome(false, e.summary)
    } catch (e: TeamReadOnlyException) {
        Outcome(false, e.message.orEmpty())
    } catch (e: DomainException) {
        Outcome(false, e.message.orEmpty()) // for example a reason that is too long
    }
}

private val ApplicationCall.dashboard: DashboardApplicationService get() = service()

private fun ApplicationCall.now() = service<TimeProvider>().now()

private suspend fun ApplicationCall.project(): Project? = dashboard.findProject(parameters["project"].orEmpty())

/** The issue behind a key or id, or null when there is none. */
@Suppress("SwallowedException") // the reason is shown as "not found"
private suspend fun ApplicationCall.issueId(ref: String): IssueId? = try {
    service<IssueApplicationService>().resolveId(ref)
} catch (e: ValidationException) {
    null
}

private fun ApplicationCall.pageNumber(): Int =
    request.queryParameters["page"]?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: 1

/** The page length asked for, which is then remembered, or else the remembered one. */
private fun ApplicationCall.pageSize(): Int {
    val asked = request.queryParameters["size"]?.toIntOrNull()?.takeIf { it in PAGE_SIZES }
    if (asked != null) {
        response.cookies.append(
            Cookie(
                SIZE_COOKIE, asked.toString(), maxAge = YEAR_SECONDS, path = "/dashboard",
                httpOnly = true, extensions = mapOf("SameSite" to "Lax")
            )
        )
        return asked
    }
    return request.cookies[SIZE_COOKIE]?.toIntOrNull()?.takeIf { it in PAGE_SIZES } ?: DEFAULT_PAGE_SIZE
}

private fun Parameters.text(name: String): String? = this[name]?.trim()?.takeIf { it.isNotEmpty() }

private fun Parameters.status(name: String) = named<IssueStatus>(name)

private inline fun <reified T : Enum<T>> Parameters.named(name: String): T? =
    text(name)?.let { value -> enumValues<T>().firstOrNull { it.name.equals(value, ignoreCase = true) } }

private fun Parameters.issueQuery(project: Project, offset: Int, limit: Int) = IssueQuery(
    projectId = project.id,
    status = status("status"),
    type = named<IssueType>("type"),
    priority = named<Priority>("priority"),
    label = text("label"),
    text = text("q"),
    sort = named<IssueSort>("sort") ?: IssueSort.ORDER,
    offset = offset,
    limit = limit
)
