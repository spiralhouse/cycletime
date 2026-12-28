package io.spiralhouse.cycletime.infrastructure.persistence

import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.SessionHolder
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.infrastructure.database.ClientSessionsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.WorkspacesTable
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNotNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInSubQuery
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update

@ThreadSafe
class ExposedAgentStateRepository(
    timeProvider: TimeProvider = SystemTimeProvider(),
    database: Database
) : BaseExposedRepository(timeProvider, database), AgentStateRepository {

    override suspend fun projectForWorkspace(path: String): ProjectId? = dbQuery {
        WorkspacesTable
            .selectAll()
            .where { WorkspacesTable.path eq path }
            .singleOrNull()
            ?.let { ProjectId(it[WorkspacesTable.projectId]) }
    }

    override suspend fun bindWorkspace(path: String, projectId: ProjectId, at: Instant): Unit = dbQuery {
        val updated = WorkspacesTable.update({ WorkspacesTable.path eq path }) {
            it[WorkspacesTable.projectId] = projectId.value
            it[boundAt] = at
        }
        if (updated == 0) {
            WorkspacesTable.insert {
                it[WorkspacesTable.path] = path
                it[WorkspacesTable.projectId] = projectId.value
                it[boundAt] = at
            }
        }
    }

    override suspend fun recordActivity(clientSession: String, at: Instant, program: String?): Unit = dbQuery {
        val updated = ClientSessionsTable.update({ ClientSessionsTable.id eq clientSession }) {
            it[lastSeenAt] = at
            if (program != null) it[clientName] = program
        }
        if (updated == 0) {
            ClientSessionsTable.insert {
                it[id] = clientSession
                it[lastSeenAt] = at
                it[clientName] = program
            }
        }
    }

    override suspend fun forgetSilent(before: Instant): Int = dbQuery {
        val holders = IssuesTable.select(IssuesTable.claimedBy).where { IssuesTable.claimedBy.isNotNull() }
        ClientSessionsTable.deleteWhere { (lastSeenAt less before) and (id notInSubQuery holders) }
    }

    /** One person's own server has nobody to name. */
    override suspend fun holders(clientSessions: Collection<String>): Map<String, SessionHolder> = emptyMap()

    override suspend fun lastActivity(clientSessions: Collection<String>): Map<String, Instant> = dbQuery {
        if (clientSessions.isEmpty()) {
            emptyMap()
        } else {
            ClientSessionsTable
                .selectAll()
                .where { ClientSessionsTable.id inList clientSessions }
                .associate { it[ClientSessionsTable.id] to it[ClientSessionsTable.lastSeenAt] }
        }
    }
}
