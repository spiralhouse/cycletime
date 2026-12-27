package io.spiralhouse.cycletime.domain.services

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId

/**
 * The next-task rule of ADR-010, stated for users in docs/reference/next-task.md.
 */
object NextTaskRule {

    enum class Why { RESUME_OWN, RESUME_ABANDONED, NEW }

    data class Choice(val issue: Issue, val why: Why, val readyCount: Int)

    /**
     * @param caller the asking session
     * @param claimIsLive whether another session's claim on the issue still counts
     */
    fun choose(
        graph: TaskGraph,
        projectId: ProjectId,
        caller: String,
        claimIsLive: (Issue) -> Boolean
    ): Choice? {
        val available = graph.byId.values.filter { issue ->
            issue.projectId == projectId &&
                graph.isReady(issue) &&
                (issue.claimedBy == null || issue.claimedBy == caller || !claimIsLive(issue))
        }
        val own = available.filter { it.claimedBy == caller && it.status == IssueStatus.IN_PROGRESS }
        val order = compareByDescending<Issue> { graph.urgency(it).priority.level }.then(TaskGraph.projectOrder)
        val chosen = own.ifEmpty { available }.minWithOrNull(order) ?: return null
        val why = when {
            own.isNotEmpty() -> Why.RESUME_OWN
            chosen.status == IssueStatus.IN_PROGRESS -> Why.RESUME_ABANDONED
            else -> Why.NEW
        }
        return Choice(chosen, why, available.size)
    }
}
