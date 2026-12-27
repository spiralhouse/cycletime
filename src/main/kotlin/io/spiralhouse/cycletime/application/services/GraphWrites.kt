package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.services.TimeProvider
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

/** Whether each issue is claimed by a session that is still around and is not [caller]. */
internal suspend fun heldByOthers(
    issues: Collection<Issue>,
    caller: String,
    agentState: AgentStateRepository?,
    timeProvider: TimeProvider
): (Issue) -> Boolean {
    val claimers = issues.mapNotNull { it.claimedBy }.filter { it != caller }.toSet()
    val lastSeen = agentState?.lastActivity(claimers).orEmpty()
    val now = timeProvider.now()
    return { issue ->
        val holder = issue.claimedBy
        holder != null && holder != caller &&
            listOfNotNull(issue.claimedAt, lastSeen[holder]).maxOrNull()?.let { now - it < CLAIM_TIMEOUT } == true
    }
}
