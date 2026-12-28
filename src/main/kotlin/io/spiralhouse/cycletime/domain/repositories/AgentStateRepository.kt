package io.spiralhouse.cycletime.domain.repositories

import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.datetime.Instant

/**
 * What a caller may know about who works in a session.
 *
 * @property name short, and safe to print inside a sentence
 * @property client the program it works with, such as "Claude Code"
 */
data class SessionHolder(val name: String, val client: String?, val isCaller: Boolean)

/** A task moved from one session of a person to another, which works with [program], at [at]. */
data class Takeover(val program: String?, val at: Instant)

/**
 * What the server remembers about agents: which folder belongs to which project,
 * and when each client session was last heard from.
 */
interface AgentStateRepository {
    suspend fun projectForWorkspace(path: String): ProjectId?

    suspend fun bindWorkspace(path: String, projectId: ProjectId, at: Instant)

    /**
     * Notes a sign of life, and which program the session works with if that is known.
     *
     * @return whether the session was not known before
     */
    suspend fun recordActivity(clientSession: String, at: Instant, program: String? = null): Boolean

    /**
     * Callers name their sessions as they like, so what is remembered needs a limit: forgets the
     * sessions silent longest beyond it, but none that holds a task and not [newcomer].
     */
    suspend fun forgetSurplus(newcomer: String): Int

    suspend fun lastActivity(clientSessions: Collection<String>): Map<String, Instant>

    /** The program a session said it works with, if it did. */
    suspend fun program(clientSession: String): String?

    suspend fun recordTakeover(issue: IssueId, from: String, takeover: Takeover)

    /** How [issue] was taken from [session], unless it has had it again since. */
    suspend fun takeover(issue: IssueId, session: String): Takeover?

    suspend fun forgetTakeover(issue: IssueId, session: String)

    /** Forgets sessions last heard from before [before], unless one still holds a task. */
    suspend fun forgetSilent(before: Instant): Int

    /** Who works in these sessions. Those whose person the caller does not share a team with are left out. */
    suspend fun holders(clientSessions: Collection<String>): Map<String, SessionHolder>
}
