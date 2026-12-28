package io.spiralhouse.cycletime.dashboard.views

import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.application.services.ProjectOverview
import io.spiralhouse.cycletime.application.services.ProjectRow
import io.spiralhouse.cycletime.application.services.Waiting
import io.spiralhouse.cycletime.application.services.Worker
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.Slice
import kotlinx.datetime.Instant
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.UL
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.p
import kotlinx.html.searchInput
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.ul

fun FlowContent.projectSearch(text: String?) {
    form(action = "/dashboard", method = FormMethod.get, classes = "filters") {
        attributes["role"] = "search"
        div("grow") {
            label { htmlFor = "q"; +"Find a project" }
            searchInput(name = "q") { id = "q"; value = text.orEmpty() }
        }
        button(type = ButtonType.submit) { +"Search" }
    }
}

fun FlowContent.projectList(projects: Slice<ProjectRow>, paging: Paging, text: String?, now: Instant) {
    if (projects.total == 0) {
        if (text != null) {
            empty("No project matches \"$text\".") { p { a(href = "/dashboard") { +"Show all projects" } } }
        } else {
            empty("No projects yet.") {
                p { +"Projects appear here when your agent creates them. In Claude Code, in your project's folder, ask:" }
                p { +"\"Plan this work in CycleTime.\"" }
            }
        }
        return
    }
    ul("rows") {
        projects.items.forEach { (project, progress) ->
            li {
                p("title") {
                    a(href = projectPath(project.id)) {
                        id = "open-${project.id.value}"
                        +project.name
                    }
                }
                project.description?.takeIf { it.isNotBlank() }?.let { p("muted path") { +shorten(it) } }
                progressLine(progress, "Progress of ${project.name}")
                p("meta") {
                    project.key?.let { span { +it } }
                    span { +"Changed "; moment(project.updatedAt, now) }
                }
            }
        }
    }
    pager(paging, "project", "/dashboard", "q" to text)
}

fun FlowContent.overview(view: ProjectOverview, now: Instant) {
    view.project.description?.takeIf { it.isNotBlank() }?.let { p("prose") { +it } }
    progressLine(view.progress, "Progress of ${view.project.name}")
    nextTask(view)
    if (view.started.total > 0) {
        section {
            h2 { +"In progress" }
            ul("rows") {
                view.started.items.forEach { (issue, worker) ->
                    issueRow(view.board, issue) {
                        span {
                            +when (worker) {
                                Worker.Self -> "You started this here"
                                is Worker.Other -> named(worker) ?: "Being worked on"
                                Worker.Nobody -> "Nobody is working on it now, so the next agent may resume it"
                            }
                            issue.claimedAt?.takeIf { worker != Worker.Nobody }?.let { +", since "; moment(it, now) }
                        }
                    }
                }
            }
            moreStarted(view)
        }
    }
    if (view.top.total > 0) {
        section {
            h2 { +"Plan" }
            ul("rows") {
                view.top.items.forEach { (issue, progress) ->
                    li {
                        issueTitle(view.board, issue, part = "plan")
                        p("meta") {
                            statusBadge(issue.status)
                            span { +issue.type.label }
                            priorityMark(issue.priority)
                            if (!view.board.graph.isLeaf(issue)) {
                                span { +"${progress.finished} of ${counted(progress.total, "task")} finished" }
                            }
                        }
                        blockedBy(view.board, issue)?.let { p("blocked") { +it } }
                    }
                }
            }
            val hidden = view.top.total - view.top.items.size
            if (hidden > 0) {
                p { a(href = "${projectPath(view.project)}/issues") { +"And $hidden more. See all issues" } }
            }
        }
    }
}

private fun FlowContent.moreStarted(view: ProjectOverview) {
    val more = view.started.total - view.started.items.size
    if (more > 0) {
        val address = address("${projectPath(view.project)}/issues", "status" to "in_progress")
        p { a(href = address) { +"And $more more. See all in progress" } }
    }
}

private fun FlowContent.nextTask(view: ProjectOverview) = section {
    h2 { +"Next task" }
    val choice = view.next.choice
    if (choice != null) {
        val issue = choice.issue
        val parent = view.board.graph.ancestors(issue).firstOrNull()
        div("box next") {
            issueTitle(view.board, issue, part = "next")
            p { +"Why: ${view.next.why(view.board)}." }
            p("meta") {
                statusBadge(issue.status)
                priorityMark(issue.priority)
                parent?.let { span { +"Part of ${view.board.key(it)} ${it.title}" } }
            }
        }
        p("hint") {
            +"This is what CycleTime gives the next agent that asks. "
            +if (choice.readyCount == 1) "Nothing else is ready to start."
            else "${counted(choice.readyCount, "task")} are ready to start."
        }
        return@section
    }
    when {
        view.next.total == 0 ->
            empty("No tasks yet.") { p { +"Ask your agent to plan the work and it will add them here." } }
        view.next.unfinished == 0 -> empty("Every task is finished.")
        else -> {
            empty("Nothing is ready to start.")
            waitingList(view.board, view.next.waiting)
        }
    }
}

private fun FlowContent.waitingList(board: Board, waiting: List<Waiting>) {
    ul("rows") {
        waiting.take(MAX_WAITING).forEach { item ->
            li {
                issueTitle(board, item.issue, part = "waiting")
                p("meta") {
                    +if (item.blockers.isNotEmpty()) blockedBy(board, item.issue).orEmpty()
                    else item.note.orEmpty().replaceFirstChar { it.uppercase() }
                }
            }
        }
    }
    if (waiting.size > MAX_WAITING) p("hint") { +"And ${waiting.size - MAX_WAITING} more." }
}

/** @param part names the list when one page shows an issue twice, so that ids stay unique */
fun FlowContent.issueTitle(board: Board, issue: Issue, part: String = "open") {
    val key = board.key(issue)
    p("title") {
        a(href = issuePath(issue.id)) {
            id = "$part-$key"
            +"$key ${issue.title}"
        }
    }
}

/** An issue in a list: title, status, and what stops it. */
fun UL.issueRow(board: Board, issue: Issue, more: FlowContent.() -> Unit = {}) = li {
    issueTitle(board, issue)
    div("meta") {
        statusBadge(issue.status)
        priorityMark(issue.priority)
        more()
    }
    blockedBy(board, issue)?.let { p("blocked") { +it } }
}

private fun shorten(text: String): String =
    text.lineSequence().first().let { if (it.length > MAX_LINE) it.take(MAX_LINE).trimEnd() + "..." else it }

private const val MAX_WAITING = 10
private const val MAX_LINE = 200
