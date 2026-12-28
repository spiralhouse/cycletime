package io.spiralhouse.cycletime.dashboard.views

import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.application.services.IssueDetails
import io.spiralhouse.cycletime.application.services.IssueList
import io.spiralhouse.cycletime.application.services.ProjectBoard
import io.spiralhouse.cycletime.application.services.Worker
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueSort
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import kotlinx.datetime.Instant
import kotlinx.html.ButtonType
import kotlinx.html.DL
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.dd
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.ol
import kotlinx.html.option
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.searchInput
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.summary
import kotlinx.html.ul

private val SORTS = mapOf(
    IssueSort.ORDER to "Project order",
    IssueSort.PRIORITY to "Priority",
    IssueSort.UPDATED to "Last changed"
)

/** The filters as address parameters, leaving out those that are not set. */
fun IssueQuery.parameters(): Array<Pair<String, Any?>> = arrayOf(
    "q" to text,
    "status" to status?.name?.lowercase(),
    "type" to type?.name?.lowercase(),
    "priority" to priority?.name?.lowercase(),
    "label" to label,
    "sort" to sort.takeIf { it != IssueSort.ORDER }?.name?.lowercase()
)

private val IssueQuery.isFiltered: Boolean
    get() = listOf(text, status, type, priority, label).any { it != null }

fun FlowContent.issueFilters(list: IssueList) {
    val query = list.query
    form(action = "${projectPath(list.project)}/issues", method = FormMethod.get, classes = "filters") {
        attributes["role"] = "search"
        div("grow") {
            label { htmlFor = "q"; +"Text or key" }
            searchInput(name = "q") { id = "q"; value = query.text.orEmpty() }
        }
        choice("status", "Status", IssueStatus.entries.map { it.name to it.label }, query.status?.name)
        choice("type", "Type", IssueType.entries.map { it.name to it.label }, query.type?.name)
        choice("priority", "Priority", Priority.entries.reversed().map { it.name to it.label }, query.priority?.name)
        // A label that no issue has any more still shows, so that the filter can be seen and removed.
        val labels = (list.labels + listOfNotNull(query.label)).distinctBy { it.lowercase() }
        if (labels.isNotEmpty()) {
            div {
                label { htmlFor = "label"; +"Label" }
                select {
                    id = "label"
                    name = "label"
                    option { value = ""; +"Any" }
                    labels.forEach {
                        option { value = it; selected = it.equals(query.label, ignoreCase = true); +it }
                    }
                }
            }
        }
        div {
            label { htmlFor = "sort"; +"Order" }
            select {
                id = "sort"
                name = "sort"
                SORTS.forEach { (sort, text) ->
                    option { value = sort.name.lowercase(); selected = sort == query.sort; +text }
                }
            }
        }
        button(type = ButtonType.submit) { +"Apply" }
        if (query.isFiltered) {
            a(href = "${projectPath(list.project)}/issues", classes = "button quiet") { +"Clear" }
        }
    }
}

private fun FlowContent.choice(name: String, text: String, options: List<Pair<String, String>>, current: String?) =
    div {
        label { htmlFor = name; +text }
        select {
            id = name
            this.name = name
            option { value = ""; +"Any" }
            options.forEach { (key, shown) ->
                option { value = key.lowercase(); selected = key == current; +shown }
            }
        }
    }

fun FlowContent.issueList(list: IssueList, now: Instant) {
    val query = list.query
    if (list.issues.total == 0) {
        if (query.isFiltered) empty("No issue matches these filters.")
        else empty("No issues yet.") { p { +"Ask your agent to plan the work and it will add them here." } }
        return
    }
    ul("rows") {
        list.issues.items.forEach { issue ->
            issueRow(list.board, issue) {
                span { +issue.type.label }
                if (issue.labels.isNotEmpty()) span { +"Labels: ${issue.labels.joinToString(", ")}" }
                span { +"Changed "; moment(issue.updatedAt, now) }
            }
        }
    }
    pager(
        Paging(query.offset, query.limit, list.issues.total), "issue",
        "${projectPath(list.project)}/issues", *query.parameters()
    )
}

fun FlowContent.projectBoard(view: ProjectBoard) {
    div("board") {
        view.columns.forEach { (status, cards) ->
            section("column") {
                attributes["data-status"] = status.name.lowercase()
                attributes["aria-labelledby"] = "column-${status.name.lowercase()}"
                h2 {
                    id = "column-${status.name.lowercase()}"
                    span { +status.label }
                    span("muted") { +cards.total.toString() }
                }
                ol { cards.items.forEach { card(view, it) } }
                val hidden = cards.total - cards.items.size
                if (hidden > 0) {
                    a(href = address("${projectPath(view.project)}/issues", "status" to status.name.lowercase())) {
                        +"$hidden more in the list"
                    }
                }
            }
        }
    }
}

private fun kotlinx.html.OL.card(view: ProjectBoard, issue: Issue) {
    val key = view.board.key(issue)
    li("card") {
        attributes["draggable"] = "true"
        attributes["data-key"] = key
        issueTitle(view.board, issue)
        blockedBy(view.board, issue)?.let { p("blocked") { +it } }
        div("meta") {
            priorityMark(issue.priority)
            details {
                summary {
                    id = "move-$key"
                    +"Move"
                    span("hidden") { +" $key" }
                }
                moveButtons(key, issue, view.columns.keys.toList(), "${projectPath(view.project)}/board")
            }
        }
    }
}

/** @param from how far into the lists of other tasks the page starts */
fun FlowContent.issueDetails(view: IssueDetails, now: Instant, from: Int = 0) {
    val (_, issue, board) = view
    val graph = board.graph
    val key = board.key(issue)
    p("meta") {
        statusBadge(issue.status)
        span { +issue.type.label }
        priorityMark(issue.priority)
    }
    blockedBy(board, issue)?.let { p("blocked") { +it } }

    val description = issue.description
    if (description.isNullOrBlank()) p("muted") { +"No description." } else p("prose") { +description }

    if (graph.isLeaf(issue)) {
        h2 { +"Move to" }
        moveButtons(key, issue, IssueStatus.entries, issuePath(issue.id))
    }

    val children = graph.children(issue)
    val blockers = graph.blockers(issue)
    val blocking = graph.blocking(issue)
    related(board, "Subtasks", children, from)
    if (!graph.isLeaf(issue)) p("hint") { +"Its status follows its subtasks." }
    related(board, "Blocked by", blockers, from)
    related(board, "Blocks", blocking, from)
    relatedPages(issue, maxOf(children.size, blockers.size, blocking.size), from)

    h2 { +"Details" }
    dl("facts") {
        graph.ancestors(issue).firstOrNull()?.let {
            fact("Part of") { a(href = issuePath(it.id)) { id = "parent"; +"${board.key(it)} ${it.title}" } }
        }
        if (issue.status == IssueStatus.IN_PROGRESS && graph.isLeaf(issue)) {
            fact("Worked on by") { +workedOnBy(view.worker) }
        }
        if (issue.estimate.hasValue()) fact("Estimate") { +issue.estimate.value.toString() }
        issue.assigneeId?.let { fact("Assigned to") { +it } }
        if (issue.labels.isNotEmpty()) fact("Labels") { +issue.labels.joinToString(", ") }
        fact("Created") { moment(issue.createdAt, now) }
        fact("Last changed") { moment(issue.updatedAt, now) }
    }
}

private fun workedOnBy(worker: Worker): String = when (worker) {
    Worker.Self -> "You, from this dashboard"
    is Worker.Other -> named(worker) ?: "An agent session or another person"
    Worker.Nobody -> "Nobody now; the next agent may resume it"
}

private fun DL.fact(name: String, value: FlowContent.() -> Unit) {
    dt { +name }
    dd { value() }
}

private const val MAX_RELATED = 50

private fun FlowContent.related(board: Board, title: String, issues: List<Issue>, from: Int) {
    if (issues.isEmpty()) return
    h2 { +title }
    if (issues.size > MAX_RELATED || from > 0) {
        val shown = if (from < issues.size) "${from + 1} to ${minOf(from + MAX_RELATED, issues.size)}" else "None"
        p("hint") { +"$shown of ${issues.size}" }
    }
    ul("rows") {
        issues.sortedWith(TaskGraph.projectOrder).drop(from).take(MAX_RELATED).forEach { issueRow(board, it) }
    }
}

/** The way through lists of other tasks too long to show at once. */
private fun FlowContent.relatedPages(issue: Issue, longest: Int, from: Int) {
    if (longest <= MAX_RELATED && from == 0) return
    nav("pager") {
        attributes["aria-label"] = "Pages"
        fun to(offset: Int) = address(issuePath(issue.id), "from" to offset.takeIf { it > 0 })
        // From past the end, back means the last entries, not another empty part
        if (from > 0) a(href = to(maxOf(0, minOf(from, longest) - MAX_RELATED)), classes = "button quiet") { +"Previous" }
        if (from < longest - MAX_RELATED) a(href = to(from + MAX_RELATED), classes = "button quiet") { +"Next" }
    }
}
