package io.spiralhouse.cycletime.dashboard.views

import io.spiralhouse.cycletime.domain.TextLimits
import io.ktor.http.formUrlEncode
import io.ktor.http.parametersOf
import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.application.services.Progress
import io.spiralhouse.cycletime.application.services.Worker
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.web.NOTICE_TEXT
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FlowOrPhrasingContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.id
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.progress
import kotlinx.html.select
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.span
import kotlinx.html.textInput
import kotlinx.html.time
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

val PAGE_SIZES = listOf(25, 50, 100, 200)
const val DEFAULT_PAGE_SIZE = 50

// Links name things by id: two teams may use the same project key. A key works too when typed in.
fun projectPath(id: ProjectId): String = "/dashboard/projects/${id.value}"

fun projectPath(project: Project): String = projectPath(project.id)

fun issuePath(id: IssueId): String = "/dashboard/issues/${id.value}"

/** An address with those of [parameters] that have a value. */
fun address(path: String, vararg parameters: Pair<String, Any?>): String {
    val query = parameters.filter { it.second != null }.map { (name, value) -> name to listOf(value.toString()) }
    return if (query.isEmpty()) path else "$path?${parametersOf(*query.toTypedArray()).formUrlEncode()}"
}

val IssueStatus.label: String get() = sentence(name)
val IssueType.label: String get() = sentence(name)
val Priority.label: String get() = sentence(name)

private fun sentence(name: String) = name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

fun counted(number: Int, one: String, many: String = "${one}s"): String = "$number ${if (number == 1) one else many}"

fun FlowOrPhrasingContent.statusBadge(status: IssueStatus) =
    span("badge ${status.name.lowercase()}") { +status.label }

fun FlowOrPhrasingContent.priorityMark(priority: Priority) {
    if (priority != Priority.NONE) span("priority ${priority.name.lowercase()}") { +"${priority.label} priority" }
}

/** What stops an unfinished issue, or null. The same facts an agent is refused with. */
fun blockedBy(board: Board, issue: Issue): String? {
    if (issue.isFinished) return null
    val keys = board.keys(board.graph.openBlockers(issue))
    val parent = board.graph.heldByAncestor(issue)
    return listOfNotNull(
        keys.takeIf { it.isNotEmpty() }?.let { "Waits for ${named(it)}" },
        issue.blockedReason?.let { "Marked blocked: $it" },
        parent?.let { "Its parent ${board.key(it)} is ${it.blockedReason?.let { why -> "blocked: $why" } ?: "canceled"}" }
    ).takeIf { it.isNotEmpty() }?.joinToString(". ")
}

/** "Ann (Claude Code)", or null for somebody the reader is not told the name of. */
fun named(worker: Worker.Other): String? = worker.name?.let { name ->
    name.replaceFirstChar { it.uppercase() } + worker.via?.let { " ($it)" }.orEmpty()
}

private fun named(keys: List<String>): String =
    if (keys.size <= MAX_NAMED) keys.joinToString(", ")
    else "${keys.take(MAX_NAMED).joinToString(", ")} and ${keys.size - MAX_NAMED} more"

fun FlowContent.progressLine(progress: Progress, name: String) {
    if (progress.total == 0) {
        p("meta") { +"No tasks" }
        return
    }
    progress {
        max = progress.total.toString()
        value = progress.finished.toString()
        attributes["aria-label"] = name
    }
    p("meta") {
        +"${progress.done} of ${counted(progress.total, "task")} done"
        if (progress.canceled > 0) +", ${progress.canceled} canceled"
    }
}

/** How long ago, for people; the exact time is in the element. */
fun FlowOrPhrasingContent.moment(at: Instant, now: Instant) {
    val age = now - at
    time {
        dateTime = at.toString()
        attributes["title"] = at.toString()
        +when {
            age < 1.minutes -> "just now"
            age < 1.hours -> "${counted(age.inWholeMinutes.toInt(), "minute")} ago"
            age < 1.days -> "${counted(age.inWholeHours.toInt(), "hour")} ago"
            age < 30.days -> "${counted(age.inWholeDays.toInt(), "day")} ago"
            else -> "on ${at.toLocalDateTime(TimeZone.UTC).date}"
        }
    }
}

enum class Tab(val label: String, val suffix: String) {
    OVERVIEW("Overview", ""), BOARD("Board", "/board"), ISSUES("Issues", "/issues")
}

fun FlowContent.projectTabs(project: Project, current: Tab) = nav("tabs") {
    attributes["aria-label"] = "Project"
    Tab.entries.forEach {
        a(href = projectPath(project) + it.suffix) {
            if (it == current) attributes["aria-current"] = "page"
            +it.label
        }
    }
}

/**
 * One button per status the task can be moved to. Works as a plain form; with scripts the
 * answer replaces the live part of the page. [action] receives issue, from and status.
 */
fun FlowContent.moveButtons(key: String, issue: Issue, targets: List<IssueStatus>, action: String) {
    form(action = action, method = FormMethod.post, classes = "moves") {
        attributes["hx-post"] = action
        attributes["hx-target"] = "#live"
        attributes["hx-swap"] = "outerHTML"
        hiddenInput(name = "issue") { value = issue.id.value }
        hiddenInput(name = "from") { value = issue.status.name.lowercase() }
        targets.filter { it != issue.status }.forEach { status ->
            button(type = ButtonType.submit, name = "status", classes = "quiet") {
                id = "$key-${status.name.lowercase()}"
                value = status.name.lowercase()
                +status.label
            }
        }
    }
}

/** Asks why, and then makes the refused move although someone else holds the task. */
fun FlowContent.takeOverForm(issue: IssueId, from: IssueStatus, to: IssueStatus, action: String) {
    form(action = action, method = FormMethod.post, classes = "takeover") {
        attributes["hx-post"] = action
        attributes["hx-target"] = "#live"
        attributes["hx-swap"] = "outerHTML"
        hiddenInput(name = "issue") { value = issue.value }
        hiddenInput(name = "from") { value = from.name.lowercase() }
        hiddenInput(name = "status") { value = to.name.lowercase() }
        hiddenInput(name = "force") { value = "true" }
        label {
            htmlFor = "reason"
            +"Why are you taking it over?"
        }
        textInput(name = "reason") {
            id = "reason"
            attributes["aria-describedby"] = NOTICE_TEXT
            required = true
            maxLength = "${TextLimits.REASON}"
        }
        button(type = ButtonType.submit) { +"Take it over" }
    }
}

class Paging(val offset: Int, val size: Int, val total: Int) {
    val number: Int get() = offset / size + 1
    val last: Int get() = maxOf(1, (total + size - 1) / size)
}

/** Which part of a list this is, the way to the others, and how long a page is. */
fun FlowContent.pager(paging: Paging, noun: String, path: String, vararg filters: Pair<String, Any?>) {
    nav("pager") {
        attributes["aria-label"] = "Pages"
        span("count") {
            val end = minOf(paging.offset + paging.size, paging.total)
            +if (paging.last == 1) counted(paging.total, noun)
            else "${paging.offset + 1} to $end of ${counted(paging.total, noun)}"
        }
        fun to(page: Int) = address(path, *filters, "page" to page)
        if (paging.number > 1) {
            a(href = to(paging.number - 1), classes = "button quiet") { id = "previous"; +"Previous" }
        }
        if (paging.number < paging.last) {
            a(href = to(paging.number + 1), classes = "button quiet") { id = "next"; +"Next" }
        }
        if (paging.total > PAGE_SIZES.first()) sizeForm(paging.size, path, filters)
    }
}

private fun FlowContent.sizeForm(size: Int, path: String, filters: Array<out Pair<String, Any?>>) {
    form(action = path, method = FormMethod.get) {
        filters.forEach { (name, value) ->
            if (value != null) hiddenInput(name = name) { this.value = value.toString() }
        }
        label {
            htmlFor = "size"
            +"Per page"
        }
        select {
            id = "size"
            name = "size"
            PAGE_SIZES.forEach { option { value = "$it"; selected = it == size; +"$it" } }
        }
        button(type = ButtonType.submit, classes = "quiet") { id = "size-apply"; +"Show" }
    }
}

fun FlowContent.empty(text: String, more: FlowContent.() -> Unit = {}) = div("empty") {
    p { +text }
    more()
}

private const val MAX_NAMED = 3
