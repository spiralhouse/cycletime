package io.spiralhouse.cycletime.domain.repositories

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId

/** Which live issues to show, in which order, and which part of them. */
data class IssueQuery(
    /** null for every project */
    val projectId: ProjectId?,
    val status: IssueStatus? = null,
    val type: IssueType? = null,
    val priority: Priority? = null,
    val label: String? = null,
    /** Matches the title, the description, or the issue number. */
    val text: String? = null,
    val sort: IssueSort = IssueSort.ORDER,
    val offset: Int = 0,
    val limit: Int = 50,
    val parentId: IssueId? = null,
    /** When set, only issues of these projects: what keeps a team to its own. */
    val among: Set<ProjectId>? = null
)

/** [ORDER] is the order tasks are picked in when nothing else decides. */
enum class IssueSort { ORDER, PRIORITY, UPDATED }

private fun IssueQuery.isWithin(issue: Issue): Boolean =
    (parentId == null || issue.parentId == parentId) && (among == null || issue.projectId in among)

internal fun IssueQuery.matches(issue: Issue): Boolean =
    isWithin(issue) &&
        (status == null || issue.status == status) &&
        (type == null || issue.type == type) &&
        (priority == null || issue.priority == priority) &&
        (label == null || issue.labels.any { it.equals(label, ignoreCase = true) }) &&
        (text == null || issue.title.contains(text, ignoreCase = true) ||
            issue.description?.contains(text, ignoreCase = true) == true ||
            (number != null && issue.number == number))

/** The issue number when [IssueQuery.text] is one, alone or as part of a key such as ACME-12. */
val IssueQuery.number: Int? get() = text?.let { NUMBER.matchEntire(it.trim()) }?.groupValues?.get(1)?.toIntOrNull()

private val NUMBER = Regex("(?:[A-Za-z][A-Za-z0-9]*-)?([0-9]{1,9})")

internal val IssueSort.comparator: Comparator<Issue>
    get() = when (this) {
        IssueSort.ORDER -> TaskGraph.projectOrder
        IssueSort.PRIORITY -> compareByDescending<Issue> { it.priority.level }.then(TaskGraph.projectOrder)
        IssueSort.UPDATED -> compareByDescending<Issue> { it.updatedAt }.then(TaskGraph.projectOrder)
    }

/** One page of a longer list, and how long the whole list is. */
data class Slice<T>(val items: List<T>, val total: Int)
