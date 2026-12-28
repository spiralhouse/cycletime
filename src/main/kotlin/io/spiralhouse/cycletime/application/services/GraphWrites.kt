package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.application.context.isEndedSessionName
import io.spiralhouse.cycletime.application.context.isPlainSessionName
import io.spiralhouse.cycletime.application.context.isSessionOfCallingAgentsPerson
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.SessionHolder
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.Instant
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
 * A live claim of another session.
 *
 * @property who whose it is, as the caller may know it; null where nobody is named
 * @property via the program or page it was made with, if known
 * @property note what to tell the caller
 * @property unnamed the same without a name, for text that is kept with the task: others read
 *   that too, and it may be copied to an issue tracker outside the team
 */
internal class Hold(val who: String?, val via: String?, val note: String, val unnamed: String) {
    /** The session holding it, and when it was last heard from. */
    lateinit var session: String
    lateinit var lastHeard: Instant

    /**
     * The calling agent's person holds it in a session that cannot say when it is over: starting
     * or finishing the task is not refused, and moves it.
     */
    var takeable = false
}

/** The issues claimed by a live session other than [caller]. */
internal suspend fun heldByOthers(
    issues: Collection<Issue>,
    caller: String,
    agentState: AgentStateRepository?,
    timeProvider: TimeProvider
): Map<IssueId, Hold> {
    val claimed = issues.filter { it.claimedBy != null && it.claimedBy != caller && !it.isFinished && !it.isInterrupted }
    if (claimed.isEmpty()) return emptyMap()
    val sessions = claimed.mapNotNull { it.claimedBy }.toSet()
    val lastSeen = agentState?.lastActivity(sessions).orEmpty()
    val holders = agentState?.holders(sessions).orEmpty()
    val onPage = currentRequestContext()?.browserSession == true
    val now = timeProvider.now()
    return claimed.mapNotNull { issue ->
        val heard = listOfNotNull(issue.claimedAt, lastSeen[issue.claimedBy]).maxOrNull()
        if (heard == null || now - heard >= CLAIM_TIMEOUT) return@mapNotNull null
        val session = checkNotNull(issue.claimedBy)
        val own = isSessionOfCallingAgentsPerson(session)
        // What a session that the server ended had is free to its person, and to others in time.
        if (own && session.isEndedSessionName) return@mapNotNull null
        val minutes = issue.claimedAt?.let { (now - it).inWholeMinutes } ?: 0
        val hold = hold(issue, holders[session], minutes, onPage)
        hold.session = session
        hold.lastHeard = heard
        hold.takeable = own && session.isPlainSessionName
        issue.id to hold
    }.toMap()
}

private fun hold(issue: Issue, holder: SessionHolder?, minutes: Long, onPage: Boolean): Hold {
    val ago = if (minutes < 1) "just now" else "$minutes min ago"
    val since = if (minutes < 1) ago else "since $ago"
    val unnamed = when {
        issue.isStartedOnDashboard -> "started on the dashboard ($ago)"
        issue.status == IssueStatus.IN_PROGRESS -> "another session is working on it ($since)"
        else -> "offered to another session $ago"
    }
    return if (holder == null) Hold(null, null, unnamed, unnamed) else namedHold(issue, holder, minutes, onPage, unnamed)
}

private fun namedHold(issue: Issue, holder: SessionHolder, minutes: Long, onPage: Boolean, unnamed: String): Hold {
    val ago = if (minutes < 1) "just now" else "$minutes min ago"
    val since = if (minutes < 1) ago else "since $minutes min"
    val who = when {
        !holder.isCaller -> holder.name
        !issue.isStartedOnDashboard -> "another session of yours"
        // An agent reads this as well, and "you" would be the agent.
        else -> if (onPage) "you" else "the person you work for"
    }
    val program = listOfNotNull(holder.client)
    return when {
        issue.isStartedOnDashboard -> Hold(who, "dashboard", "$who started it on the dashboard $ago", unnamed)
        issue.status == IssueStatus.IN_PROGRESS ->
            Hold(who, holder.client, "$who is working on it (${(program + since).joinToString(", ")})", unnamed)
        else -> Hold(who, holder.client, "offered to $who${program.joinToString("") { " ($it)" }} $ago", unnamed)
    }
}
