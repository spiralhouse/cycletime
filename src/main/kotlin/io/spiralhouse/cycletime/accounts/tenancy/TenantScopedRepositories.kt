package io.spiralhouse.cycletime.accounts.tenancy

import io.spiralhouse.cycletime.accounts.MembershipsTable
import io.spiralhouse.cycletime.accounts.UsersTable
import io.spiralhouse.cycletime.application.services.DASHBOARD_SESSION
import io.spiralhouse.cycletime.domain.entities.AuditLog
import io.spiralhouse.cycletime.domain.entities.Session
import io.spiralhouse.cycletime.domain.entities.Workflow
import io.spiralhouse.cycletime.domain.exceptions.ProjectNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.SessionNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.Takeover
import io.spiralhouse.cycletime.domain.repositories.AuditLogRepository
import io.spiralhouse.cycletime.domain.repositories.SessionHolder
import io.spiralhouse.cycletime.domain.repositories.SessionRepository
import io.spiralhouse.cycletime.domain.repositories.WorkflowRepository
import io.spiralhouse.cycletime.domain.valueobjects.AuditLogId
import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.domain.valueobjects.SessionKey
import io.spiralhouse.cycletime.domain.valueobjects.WorkflowId
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.infrastructure.database.ClientSessionsTable
import io.spiralhouse.cycletime.infrastructure.database.TaskTakeoversTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import io.spiralhouse.cycletime.infrastructure.database.SessionStatesTable
import io.spiralhouse.cycletime.infrastructure.persistence.deleteSurplusSessions
import io.spiralhouse.cycletime.infrastructure.persistence.forgetTakeoversOfForgotten
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inSubQuery
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.Query
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.concat
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNotNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.like
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInSubQuery
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.stringLiteral
import org.jetbrains.exposed.sql.update

/** How many sessions of one person each team remembers. */
private const val MAX_SESSIONS_PER_PERSON = 200

/**
 * Sessions carry the team they were created in, because an agent connection's session has no
 * project. Expiry clean-up runs with no caller and may delete any expired session.
 */
class TenantScopedSessionRepository(
    private val inner: SessionRepository,
    private val tenancy: Tenancy
) : SessionRepository {

    /** The person whose sessions alone are seen; null for the server's own work on a team's data. */
    private suspend fun person(): String? =
        currentRequestContext()?.principal?.userId?.takeUnless { it.startsWith("system:") }

    /** An agent session is its user's alone: teammates neither use it nor learn that it exists. */
    private suspend fun reachable(): Op<Boolean> {
        val inTeam = SessionStatesTable.teamId inList tenancy.teams()
        return person()?.let { inTeam and (SessionStatesTable.ownerId eq it) } ?: inTeam
    }

    private suspend fun visibleKeys(): Set<String> {
        if (tenancy.teams().isEmpty()) return emptySet()
        val reachable = reachable()
        return tenancy.tx {
            SessionStatesTable.select(SessionStatesTable.sessionKey)
                .where { reachable }
                .mapTo(HashSet()) { it[SessionStatesTable.sessionKey] }
        }
    }

    private suspend fun List<Session>.visible(): List<Session> {
        val mine = visibleKeys()
        return filter { it.sessionKey.value in mine }
    }

    private suspend fun background() = currentRequestContext() == null

    override suspend fun findByKey(sessionKey: SessionKey) =
        inner.findByKey(sessionKey)?.takeIf { sessionKey.value in visibleKeys() }

    override suspend fun exists(sessionKey: SessionKey) = findByKey(sessionKey) != null
    override suspend fun findByProject(projectId: ProjectId) = inner.findByProject(projectId).visible()
    override suspend fun findRecentSessions(since: Instant) = inner.findRecentSessions(since).visible()
    override suspend fun findAll() = inner.findAll().visible()
    override suspend fun count() = visibleKeys().size

    override suspend fun findExpiredSessions(before: Instant) =
        inner.findExpiredSessions(before).let { if (background()) it else it.visible() }

    override suspend fun save(session: Session) = tenancy.tx {
        val key = session.sessionKey.value
        val stored = SessionStatesTable.selectAll().where { SessionStatesTable.sessionKey eq key }.singleOrNull()
        val teams = tenancy.teams()
        val team = if (stored != null) stored[SessionStatesTable.teamId] else teams.firstOrNull()
        val person = person()
        val foreign = stored != null && person != null && stored[SessionStatesTable.ownerId] != person
        if (team == null || team !in teams || foreign) throw SessionNotFoundException(key)
        session.projectId?.let {
            if (tenancy.projects()[it.value] != team) throw ProjectNotFoundException(it.value)
        }
        inner.save(session)
        SessionStatesTable.update({ SessionStatesTable.sessionKey eq key }) {
            it[teamId] = team
            if (stored == null) it[ownerId] = person
        }
        Unit
    }

    override suspend fun delete(sessionKey: SessionKey) {
        if (sessionKey.value in visibleKeys()) inner.delete(sessionKey)
    }

    override suspend fun deleteExpiredSessions(before: Instant): Int {
        if (background()) return inner.deleteExpiredSessions(before)
        val reachable = reachable()
        return tenancy.tx {
            SessionStatesTable.deleteWhere { reachable and (SessionStatesTable.lastActivity less before) }
        }
    }
}

/**
 * Folder bindings are kept per person, so two people with the same folder path do not share one.
 * Session activity is kept per team, so teammates' claims can be seen to be alive and nobody else's.
 */
class TenantScopedAgentStateRepository(
    private val inner: AgentStateRepository,
    private val tenancy: Tenancy
) : AgentStateRepository {

    private suspend fun userKey(path: String): String? {
        val user = currentRequestContext()?.principal?.userId
        return if (user == null || tenancy.teams().isEmpty()) null else "$user:$path"
    }

    override suspend fun projectForWorkspace(path: String): ProjectId? =
        userKey(path)?.let { inner.projectForWorkspace(it) }?.takeIf { it.value in tenancy.projects() }

    override suspend fun bindWorkspace(path: String, projectId: ProjectId, at: Instant) {
        val key = userKey(path)
        if (key == null || projectId.value !in tenancy.projects()) throw ProjectNotFoundException(projectId.value)
        inner.bindWorkspace(key, projectId, at)
    }

    override suspend fun recordActivity(clientSession: String, at: Instant, program: String?): Boolean =
        tenancy.teams().map { inner.recordActivity("$it/$clientSession", at, program) }.any { it }

    /** Security puts the user id in front of a session's name, so the limit can be each person's own. */
    override suspend fun forgetSurplus(newcomer: String): Int = tenancy.teams().sumOf { team ->
        tenancy.tx {
            val own = ClientSessionsTable.id like "$team/${newcomer.substringBefore('|')}|%"
            deleteSurplusSessions(MAX_SESSIONS_PER_PERSON, "$team/$newcomer", own, holdersIn(team))
                .also { if (it > 0) forgetTakeoversIn(team) }
        }
    }

    override suspend fun lastActivity(clientSessions: Collection<String>): Map<String, Instant> {
        val keys = tenancy.teams().flatMap { team -> clientSessions.map { "$team/$it" to it } }.toMap()
        val seen = mutableMapOf<String, Instant>()
        inner.lastActivity(keys.keys).forEach { (key, at) ->
            val session = keys.getValue(key)
            if (seen[session]?.let { at > it } != false) seen[session] = at
        }
        return seen
    }

    override suspend fun forgetSilent(before: Instant): Int = tenancy.teams().sumOf { team ->
        tenancy.tx {
            ClientSessionsTable.deleteWhere {
                (id like "$team/%") and (lastSeenAt less before) and (id notInSubQuery holdersIn(team))
            }.also { forgetTakeoversIn(team) }
        }
    }

    override suspend fun program(clientSession: String): String? =
        tenancy.teams().firstNotNullOfOrNull { inner.program("$it/$clientSession") }

    // A session's name has its person's id in it, and the caller has already found the task.
    override suspend fun recordTakeover(issue: IssueId, from: String, takeover: Takeover) =
        inner.recordTakeover(issue, from, takeover)

    override suspend fun takeover(issue: IssueId, session: String): Takeover? = inner.takeover(issue, session)

    override suspend fun forgetTakeover(issue: IssueId, session: String) = inner.forgetTakeover(issue, session)

    private fun forgetTakeoversIn(team: String) = forgetTakeoversOfForgotten(
        TaskTakeoversTable.issueId inSubQuery
            IssuesTable.innerJoin(ProjectsTable).select(IssuesTable.id).where { ProjectsTable.teamId eq team },
        concat(stringLiteral("$team/"), TaskTakeoversTable.clientSession)
    )

    private fun holdersIn(team: String): Query = IssuesTable.innerJoin(ProjectsTable)
        .select(concat(stringLiteral("$team/"), IssuesTable.claimedBy))
        .where { (ProjectsTable.teamId eq team) and IssuesTable.claimedBy.isNotNull() }

    override suspend fun holders(clientSessions: Collection<String>): Map<String, SessionHolder> {
        val teams = tenancy.teams()
        if (teams.isEmpty() || clientSessions.isEmpty()) return emptyMap()
        val self = currentRequestContext()?.principal?.userId
        // Security and the dashboard put the user id into the name of every session they vouch for.
        val people = clientSessions.associateWith { it.removePrefix(DASHBOARD_SESSION).substringBefore('|') }
        return tenancy.tx {
            val names = UsersTable.innerJoin(MembershipsTable)
                .select(UsersTable.id, UsersTable.login, UsersTable.displayName)
                .where { (MembershipsTable.teamId inList teams) and (UsersTable.id inList people.values.toSet()) }
                .associate { it[UsersTable.id] to shownName(it[UsersTable.displayName], it[UsersTable.login]) }
            val clients = ClientSessionsTable
                .select(ClientSessionsTable.id, ClientSessionsTable.clientName)
                .where { ClientSessionsTable.id inList teams.flatMap { team -> clientSessions.map { "$team/$it" } } }
                .associate { it[ClientSessionsTable.id].substringAfter('/') to it[ClientSessionsTable.clientName] }
            people.mapNotNull { (session, user) ->
                names[user]?.let { session to SessionHolder(it, clients[session], user == self) }
            }.toMap()
        }
    }

    /** GitHub lets people put anything into their name, also an e-mail address, which is not for others to see. */
    private fun shownName(name: String, login: String): String =
        name.takeIf { '@' !in it }?.let(OneLine::inSentence) ?: OneLine.inSentence(login) ?: "a teammate"
}

/**
 * Workflows are server-wide records with no owner, so a team server has none: showing them would
 * show one team's names to another.
 */
class TenantScopedWorkflowRepository : WorkflowRepository {
    private fun refuse(): Nothing = throw ValidationException("Custom workflows are not available on a team server")

    override suspend fun save(workflow: Workflow): Workflow = refuse()
    override suspend fun update(workflow: Workflow): Workflow = refuse()
    override suspend fun softDelete(id: WorkflowId): Unit = refuse()
    override suspend fun restore(id: WorkflowId): Unit = refuse()
    override suspend fun purge(id: WorkflowId): Unit = refuse()
    override suspend fun delete(id: WorkflowId) = false
    override suspend fun findById(id: WorkflowId): Workflow? = null
    override suspend fun findIncludingDeleted(id: WorkflowId): Workflow? = null
    override suspend fun findAll(includeDeleted: Boolean) = emptyList<Workflow>()
    override suspend fun findDeleted() = emptyList<Workflow>()
    override suspend fun findDeletedBefore(cutoffDate: Instant) = emptyList<Workflow>()
    override suspend fun existsById(id: WorkflowId) = false
    override suspend fun purgeDeletedBefore(cutoffDate: Instant) = 0
}

/** Audit entries are readable only for the projects and issues the caller can see. */
class TenantScopedAuditLogRepository(
    private val inner: AuditLogRepository,
    private val tenancy: Tenancy
) : AuditLogRepository {

    private suspend fun List<AuditLog>.visible(): List<AuditLog> {
        if (isEmpty()) return this
        val projects = tenancy.projects().keys
        if (projects.isEmpty()) return emptyList()
        val issues = tenancy.tx {
            IssuesTable.select(IssuesTable.id)
                .where { IssuesTable.projectId inList projects }
                .mapTo(HashSet()) { it[IssuesTable.id].value }
        }
        return filter { it.entityId in projects || it.entityId in issues }
    }

    override suspend fun create(auditLog: AuditLog) = inner.create(auditLog)
    override suspend fun findByEntityId(entityId: String) = inner.findByEntityId(entityId).visible()
    override suspend fun findById(id: AuditLogId) = listOfNotNull(inner.findById(id)).visible().firstOrNull()
    // Filtered before limiting, so other teams' entries take none of the caller's places.
    override suspend fun findAll(limit: Int) = inner.findAll(Int.MAX_VALUE).visible().take(limit)
}
