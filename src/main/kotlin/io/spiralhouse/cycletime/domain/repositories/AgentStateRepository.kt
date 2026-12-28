package io.spiralhouse.cycletime.domain.repositories

import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.datetime.Instant

/**
 * What a caller may know about who works in a session.
 *
 * @property name short, and safe to print inside a sentence
 * @property client the program it works with, such as "Claude Code"
 */
data class SessionHolder(val name: String, val client: String?, val isCaller: Boolean)

/**
 * What the server remembers about agents: which folder belongs to which project,
 * and when each client session was last heard from.
 */
interface AgentStateRepository {
    suspend fun projectForWorkspace(path: String): ProjectId?

    suspend fun bindWorkspace(path: String, projectId: ProjectId, at: Instant)

    suspend fun recordActivity(clientSession: String, at: Instant)

    suspend fun lastActivity(clientSessions: Collection<String>): Map<String, Instant>

    /** Notes which program a session works with. */
    suspend fun recordClient(clientSession: String, client: String, at: Instant)

    /** Who works in these sessions. Those whose person the caller does not share a team with are left out. */
    suspend fun holders(clientSessions: Collection<String>): Map<String, SessionHolder>
}
