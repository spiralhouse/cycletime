package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration.Companion.minutes

/**
 * One server process serves a database, so a process-wide lock makes each read-check-write on
 * the task graph atomic: two sessions cannot claim one task, and two edits cannot together
 * form a cycle. Not reentrant: take it only in public entry points.
 */
internal val graphLock = Mutex()

/** A claim lapses when the claiming session has been silent this long. */
val CLAIM_TIMEOUT = 30.minutes

/** A claim made on the dashboard is held under this prefix and the person's user id. */
internal const val DASHBOARD_SESSION = "dashboard:"

/** Whether the claim on this issue was made by a person on the dashboard. */
internal val Issue.isStartedOnDashboard: Boolean get() = claimedBy?.startsWith(DASHBOARD_SESSION) == true

/**
 * The issues claimed by a live session other than [caller], each with what to tell the caller.
 */
internal suspend fun heldByOthers(
    issues: Collection<Issue>,
    caller: String,
    agentState: AgentStateRepository?,
    timeProvider: TimeProvider
): Map<IssueId, String> {
    val claimed = issues.filter { it.claimedBy != null && it.claimedBy != caller && !it.isFinished && !it.isInterrupted }
    if (claimed.isEmpty()) return emptyMap()
    val lastSeen = agentState?.lastActivity(claimed.mapNotNull { it.claimedBy }.toSet()).orEmpty()
    val now = timeProvider.now()
    return claimed.mapNotNull { issue ->
        val heard = listOfNotNull(issue.claimedAt, lastSeen[issue.claimedBy]).maxOrNull()
        if (heard == null || now - heard >= CLAIM_TIMEOUT) return@mapNotNull null
        val minutes = issue.claimedAt?.let { (now - it).inWholeMinutes } ?: 0
        val note = when {
            issue.isStartedOnDashboard -> "started on the dashboard ($minutes min ago)"
            issue.status == IssueStatus.IN_PROGRESS -> "another session is working on it (since $minutes min ago)"
            else -> "offered to another session $minutes min ago"
        }
        issue.id to note
    }.toMap()
}
