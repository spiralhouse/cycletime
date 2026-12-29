package io.spiralhouse.cycletime.infrastructure.persistence

import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.SessionHolder
import io.spiralhouse.cycletime.domain.repositories.Takeover
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.infrastructure.database.ClientSessionsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.TaskTakeoversTable
import io.spiralhouse.cycletime.infrastructure.database.WorkspacesTable
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.notExists
import org.jetbrains.exposed.sql.Expression
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.Query
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inSubQuery
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNotNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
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

    override suspend fun recordActivity(clientSession: String, at: Instant, program: String?): Boolean = dbQuery {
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
        updated == 0
    }

    override suspend fun forgetSurplus(newcomer: String): Int = dbQuery {
        deleteSurplusSessions(MAX_SESSIONS, newcomer, Op.TRUE, holders())
            .also { if (it > 0) forgetTakeoversOfForgotten(Op.TRUE, TaskTakeoversTable.clientSession) }
    }

    override suspend fun forgetSilent(before: Instant): Int = dbQuery {
        ClientSessionsTable.deleteWhere { (lastSeenAt less before) and (id notInSubQuery holders()) }
            .also { forgetTakeoversOfForgotten(Op.TRUE, TaskTakeoversTable.clientSession) }
    }

    private fun holders(): Query =
        IssuesTable.select(IssuesTable.claimedBy).where { IssuesTable.claimedBy.isNotNull() }

    /** One person's own server has nobody to name. */
    override suspend fun holders(clientSessions: Collection<String>): Map<String, SessionHolder> = emptyMap()

    override suspend fun program(clientSession: String): String? = dbQuery {
        ClientSessionsTable
            .selectAll()
            .where { ClientSessionsTable.id eq clientSession }
            .singleOrNull()
            ?.get(ClientSessionsTable.clientName)
    }

    override suspend fun recordTakeover(issue: IssueId, from: String, takeover: Takeover): Unit = dbQuery {
        TaskTakeoversTable.deleteWhere { (issueId eq issue.value) and (clientSession eq from) }
        TaskTakeoversTable.insert {
            it[issueId] = issue.value
            it[clientSession] = from
            it[program] = takeover.program
            it[takenAt] = takeover.at
        }
    }

    override suspend fun takeover(issue: IssueId, session: String): Takeover? = dbQuery {
        TaskTakeoversTable
            .selectAll()
            .where { (TaskTakeoversTable.issueId eq issue.value) and (TaskTakeoversTable.clientSession eq session) }
            .singleOrNull()
            ?.let { Takeover(it[TaskTakeoversTable.program], it[TaskTakeoversTable.takenAt]) }
    }

    override suspend fun forgetTakeover(issue: IssueId, session: String): Unit = dbQuery {
        TaskTakeoversTable.deleteWhere { (issueId eq issue.value) and (clientSession eq session) }
    }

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

/** How many sessions a server for one person remembers. */
private const val MAX_SESSIONS = 1_000

/**
 * Leaves [limit] of the sessions in [scope], deleting first those heard from longest ago.
 * [newcomer] and the sessions that [holders] selects stay, even when they are more than [limit].
 */
internal fun deleteSurplusSessions(limit: Int, newcomer: String, scope: Op<Boolean>, holders: Query): Int {
    val surplus = ClientSessionsTable.selectAll().where { scope }.count() - limit
    if (surplus <= 0) return 0
    val silent = ClientSessionsTable.select(ClientSessionsTable.id)
        .where { scope and (ClientSessionsTable.id neq newcomer) and (ClientSessionsTable.id notInSubQuery holders) }
        .orderBy(ClientSessionsTable.lastSeenAt to SortOrder.ASC, ClientSessionsTable.id to SortOrder.ASC)
        .limit(surplus.toInt())
    return ClientSessionsTable.deleteWhere { id inSubQuery silent }
}

/**
 * Drops what was noted in [scope] about sessions that are no longer remembered.
 *
 * @param rememberedAs the name such a session has in the sessions table
 */
internal fun forgetTakeoversOfForgotten(scope: Op<Boolean>, rememberedAs: Expression<String>) {
    TaskTakeoversTable.deleteWhere {
        scope and notExists(ClientSessionsTable.selectAll().where { ClientSessionsTable.id eq rememberedAs })
    }
}
