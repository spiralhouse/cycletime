package io.spiralhouse.cycletime.domain.repositories

import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.datetime.Instant

/**
 * What the server remembers about agents: which folder belongs to which project,
 * and when each client session was last heard from.
 */
interface AgentStateRepository {
    suspend fun projectForWorkspace(path: String): ProjectId?

    suspend fun bindWorkspace(path: String, projectId: ProjectId, at: Instant)

    suspend fun recordActivity(clientSession: String, at: Instant)

    suspend fun lastActivity(clientSessions: Collection<String>): Map<String, Instant>
}
