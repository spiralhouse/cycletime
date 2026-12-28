package io.spiralhouse.cycletime.accounts

import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import java.util.UUID
import kotlin.time.Duration.Companion.days

/** Told after a team gained or lost a member, once the change is committed. */
fun interface SeatListener {
    suspend fun seatsChanged(teamId: String)
}

/**
 * Users, teams, memberships and invitations. Every method that reads or changes a team takes the
 * acting user and checks their role inside the same transaction. A team the actor does not belong to
 * is reported as not found, so team ids cannot be probed.
 */
class AccountService(
    private val store: AccountsDb,
    private val seats: SeatListener = SeatListener {},
    /** GitHub logins that may create teams; `*` for anyone. Empty: only the server's first team. */
    private val teamCreators: Set<String> = emptySet()
) {
    private val teamCreation = Mutex()

    suspend fun signIn(github: GitHubUser): User = store.tx {
        val existing = UsersTable.selectAll().where { UsersTable.githubId eq github.id }.singleOrNull()
        val id = existing?.get(UsersTable.id) ?: UUID.randomUUID().toString()
        val shownName = (github.name?.takeIf { it.isNotBlank() } ?: github.login).take(255)
        if (existing == null) {
            UsersTable.insert {
                it[UsersTable.id] = id
                it[githubId] = github.id
                it[login] = github.login.take(100)
                it[displayName] = shownName
                it[createdAt] = store.time.now()
            }
        } else {
            UsersTable.update({ UsersTable.id eq id }) {
                it[login] = github.login.take(100)
                it[displayName] = shownName
            }
        }
        store.audit(null, id, "user.sign_in", github.login)
        User(id, github.id, github.login, shownName)
    }

    suspend fun user(userId: String): User? = store.tx {
        UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()?.toUser()
    }

    suspend fun createTeam(userId: String, name: String): Team {
        val clean = validName(name, "Team name")
        // One at a time, so that two people cannot both claim an empty server.
        val team = teamCreation.withLock { store.tx {
            if (!mayCreateTeam(userId)) {
                throw AccountException.forbidden(
                    "This server does not let you create teams. Ask its operator, or open an invitation link"
                )
            }
            val team = Team(UUID.randomUUID().toString(), clean, store.time.now())
            TeamsTable.insert {
                it[id] = team.id
                it[TeamsTable.name] = team.name
                it[createdAt] = team.createdAt
            }
            insertMembership(team.id, userId, Role.OWNER)
            store.audit(team.id, userId, "team.create", clean)
            team
        } }
        seats.seatsChanged(team.id)
        return team
    }

    suspend fun canCreateTeam(userId: String): Boolean = store.tx { mayCreateTeam(userId) }

    private fun mayCreateTeam(userId: String): Boolean {
        val login = UsersTable.selectAll().where { UsersTable.id eq userId }.singleOrNull()
            ?.get(UsersTable.login)?.lowercase() ?: return false
        return when {
            "*" in teamCreators -> true
            teamCreators.isNotEmpty() -> login in teamCreators
            else -> TeamsTable.selectAll().empty()
        }
    }

    suspend fun teamsOf(userId: String): List<TeamMembership> = store.tx {
        (MembershipsTable innerJoin TeamsTable)
            .selectAll().where { MembershipsTable.userId eq userId }
            .orderBy(TeamsTable.createdAt)
            .map { TeamMembership(it.toTeam(), it.role()) }
    }

    /** Every team on this server. For background work only: it checks nobody's membership. */
    suspend fun allTeamIds(): List<String> = store.tx { TeamsTable.selectAll().map { it[TeamsTable.id] } }

    /** The actor's membership of [teamId], or not found. */
    suspend fun membership(actorId: String, teamId: String): TeamMembership = store.tx {
        val role = requireRole(actorId, teamId)
        val team = TeamsTable.selectAll().where { TeamsTable.id eq teamId }.single().toTeam()
        TeamMembership(team, role)
    }

    suspend fun members(actorId: String, teamId: String): List<Member> = store.tx {
        requireRole(actorId, teamId)
        (MembershipsTable innerJoin UsersTable)
            .selectAll().where { MembershipsTable.teamId eq teamId }
            .orderBy(MembershipsTable.createdAt)
            .map { Member(it.toUser(), it.role(), it[MembershipsTable.createdAt]) }
    }

    /** Returns the invitation and its link token. The token is not stored and cannot be shown again. */
    suspend fun invite(actorId: String, teamId: String, role: Role): Pair<Invitation, String> = store.tx {
        if (role == Role.OWNER) {
            throw AccountException.forbidden("Invite as admin or member, then make them an owner")
        }
        requireManager(actorId, teamId, role)
        val token = Secrets.generate(Secrets.INVITATION)
        val invitation = Invitation(
            UUID.randomUUID().toString(), teamId, role, actorId, store.time.now() + INVITATION_TTL
        )
        InvitationsTable.insert {
            it[id] = invitation.id
            it[InvitationsTable.teamId] = teamId
            it[tokenHash] = Secrets.hash(token)
            it[InvitationsTable.role] = role.wire
            it[invitedBy] = actorId
            it[createdAt] = store.time.now()
            it[expiresAt] = invitation.expiresAt
        }
        store.audit(teamId, actorId, "invitation.create", role.wire)
        invitation to token
    }

    suspend fun pendingInvitations(actorId: String, teamId: String): List<Invitation> = store.tx {
        requireManager(actorId, teamId, Role.MEMBER)
        InvitationsTable.selectAll()
            .where {
                (InvitationsTable.teamId eq teamId) and InvitationsTable.acceptedAt.isNull() and
                    InvitationsTable.revokedAt.isNull()
            }
            .orderBy(InvitationsTable.createdAt, SortOrder.DESC)
            .map { it.toInvitation() }
            .filter { it.expiresAt > store.time.now() }
    }

    suspend fun revokeInvitation(actorId: String, teamId: String, invitationId: String): Unit = store.tx {
        requireManager(actorId, teamId, Role.MEMBER)
        val row = InvitationsTable.selectAll()
            .where { (InvitationsTable.id eq invitationId) and (InvitationsTable.teamId eq teamId) }
            .singleOrNull() ?: throw AccountException.notFound("Invitation")
        requireManager(actorId, teamId, row.toInvitation().role)
        InvitationsTable.update({ InvitationsTable.id eq invitationId }) { it[revokedAt] = store.time.now() }
        store.audit(teamId, actorId, "invitation.revoke")
    }

    /** The team and role an invitation link offers, if it can still be used. */
    suspend fun previewInvitation(token: String): TeamMembership = store.tx {
        val invitation = usableInvitation(token)
        val team = TeamsTable.selectAll().where { TeamsTable.id eq invitation.teamId }.single().toTeam()
        TeamMembership(team, invitation.role)
    }

    /**
     * Joins the invited team. A link works once. Someone already in the team keeps their role and the
     * link stays unused.
     */
    suspend fun acceptInvitation(userId: String, token: String): Team {
        val (team, joined) = store.tx {
            val invitation = usableInvitation(token)
            lockTeam(invitation.teamId)
            val team = TeamsTable.selectAll().where { TeamsTable.id eq invitation.teamId }.single().toTeam()
            if (roleOf(userId, team.id) != null) return@tx team to false

            val claimed = InvitationsTable.update({
                (InvitationsTable.id eq invitation.id) and InvitationsTable.acceptedAt.isNull() and
                    InvitationsTable.revokedAt.isNull()
            }) {
                it[acceptedAt] = store.time.now()
                it[acceptedBy] = userId
            }
            if (claimed != 1) throw invalidInvitation()
            insertMembership(team.id, userId, invitation.role)
            store.audit(team.id, userId, "member.join", invitation.role.wire)
            team to true
        }
        if (joined) seats.seatsChanged(team.id)
        return team
    }

    suspend fun changeRole(actorId: String, teamId: String, userId: String, role: Role): Unit = store.tx {
        lockTeam(teamId)
        val actorRole = requireRole(actorId, teamId)
        val current = roleOf(userId, teamId) ?: throw AccountException.notFound("Member")
        if (!actorRole.canManage(current) || !actorRole.canManage(role)) {
            throw AccountException.forbidden("Your role does not allow that change")
        }
        if (current == Role.OWNER && role != Role.OWNER) requireAnotherOwner(teamId)
        MembershipsTable.update({ (MembershipsTable.teamId eq teamId) and (MembershipsTable.userId eq userId) }) {
            it[MembershipsTable.role] = role.wire
        }
        store.audit(teamId, actorId, "member.role", "$userId ${current.wire} -> ${role.wire}")
    }

    /**
     * Removes a member, or leaves when [userId] is the actor. Their tokens and agent sign-ins for this
     * team, and the invitations they created, stop working in the same transaction.
     */
    suspend fun removeMember(actorId: String, teamId: String, userId: String) {
        store.tx {
            lockTeam(teamId)
            val actorRole = requireRole(actorId, teamId)
            val current = roleOf(userId, teamId) ?: throw AccountException.notFound("Member")
            if (actorId != userId && !actorRole.canManage(current)) {
                throw AccountException.forbidden("Your role does not allow removing this member")
            }
            if (current == Role.OWNER) requireAnotherOwner(teamId)
            val now = store.time.now()
            MembershipsTable.deleteWhere {
                (MembershipsTable.teamId eq teamId) and (MembershipsTable.userId eq userId)
            }
            ApiTokensTable.update({
                (ApiTokensTable.teamId eq teamId) and (ApiTokensTable.userId eq userId) and
                    ApiTokensTable.revokedAt.isNull()
            }) { it[revokedAt] = now }
            OAuthGrantsTable.update({
                (OAuthGrantsTable.teamId eq teamId) and (OAuthGrantsTable.userId eq userId) and
                    OAuthGrantsTable.revokedAt.isNull()
            }) { it[revokedAt] = now }
            InvitationsTable.update({
                (InvitationsTable.teamId eq teamId) and (InvitationsTable.invitedBy eq userId) and
                    InvitationsTable.acceptedAt.isNull() and InvitationsTable.revokedAt.isNull()
            }) { it[revokedAt] = now }
            store.audit(teamId, actorId, if (actorId == userId) "member.leave" else "member.remove", userId)
        }
        seats.seatsChanged(teamId)
    }

    suspend fun auditLog(actorId: String, teamId: String, limit: Int = 100): List<AuditEntry> = store.tx {
        requireManager(actorId, teamId, Role.MEMBER)
        AccountAuditTable.selectAll().where { AccountAuditTable.teamId eq teamId }
            .orderBy(AccountAuditTable.id, SortOrder.DESC).limit(limit)
            .map {
                AuditEntry(
                    it[AccountAuditTable.teamId], it[AccountAuditTable.actorId], it[AccountAuditTable.action],
                    it[AccountAuditTable.detail], it[AccountAuditTable.at]
                )
            }
    }

    /** How many entries [auditLog] has to choose from. */
    suspend fun auditCount(actorId: String, teamId: String): Long = store.tx {
        requireManager(actorId, teamId, Role.MEMBER)
        AccountAuditTable.selectAll().where { AccountAuditTable.teamId eq teamId }.count()
    }

    private fun lockTeam(teamId: String) {
        TeamsTable.selectAll().where { TeamsTable.id eq teamId }.forUpdate().singleOrNull()
            ?: throw AccountException.notFound("Team")
    }

    private fun insertMembership(teamId: String, userId: String, role: Role) {
        MembershipsTable.insert {
            it[MembershipsTable.teamId] = teamId
            it[MembershipsTable.userId] = userId
            it[MembershipsTable.role] = role.wire
            it[createdAt] = store.time.now()
        }
    }

    private fun requireAnotherOwner(teamId: String) {
        val owners = MembershipsTable.selectAll()
            .where { (MembershipsTable.teamId eq teamId) and (MembershipsTable.role eq Role.OWNER.wire) }
            .count()
        if (owners < 2) {
            throw AccountException.conflict("A team needs an owner. Make someone else an owner first")
        }
    }

    private fun usableInvitation(token: String): Invitation {
        val row = InvitationsTable.selectAll()
            .where { InvitationsTable.tokenHash eq Secrets.hash(token) }
            .singleOrNull()
        val usable = row != null && row[InvitationsTable.acceptedAt] == null &&
            row[InvitationsTable.revokedAt] == null && row[InvitationsTable.expiresAt] > store.time.now()
        if (!usable) throw invalidInvitation()
        val invitation = row!!.toInvitation()
        // The invitation carries its author's authority, so it lapses when that authority does.
        val inviterRole = roleOf(invitation.invitedBy, invitation.teamId)
        if (inviterRole == null || !inviterRole.canManage(invitation.role)) throw invalidInvitation()
        return invitation
    }

    private fun invalidInvitation() =
        AccountException.invalid("This invitation link has expired, was already used, or was withdrawn")

    private fun requireManager(actorId: String, teamId: String, target: Role): Role {
        val role = requireRole(actorId, teamId)
        if (!role.canManage(target)) throw AccountException.forbidden("Your role does not allow that")
        return role
    }

    companion object {
        val INVITATION_TTL = 7.days

        internal fun roleOf(userId: String, teamId: String): Role? = MembershipsTable.selectAll()
            .where { (MembershipsTable.teamId eq teamId) and (MembershipsTable.userId eq userId) }
            .singleOrNull()?.role()

        internal fun requireRole(userId: String, teamId: String): Role =
            roleOf(userId, teamId) ?: throw AccountException.notFound("Team")

        internal fun validName(value: String, what: String): String {
            val clean = value.trim()
            if (clean.isEmpty() || clean.length > 100 || clean.any { it.isISOControl() }) {
                throw AccountException.invalid("$what must be 1 to 100 characters")
            }
            return clean
        }
    }
}

private fun ResultRow.role(): Role = Role.parse(this[MembershipsTable.role])!!

internal fun ResultRow.toUser() = User(
    this[UsersTable.id], this[UsersTable.githubId], this[UsersTable.login], this[UsersTable.displayName]
)

private fun ResultRow.toTeam() = Team(this[TeamsTable.id], this[TeamsTable.name], this[TeamsTable.createdAt])

private fun ResultRow.toInvitation() = Invitation(
    this[InvitationsTable.id],
    this[InvitationsTable.teamId],
    Role.parse(this[InvitationsTable.role])!!,
    this[InvitationsTable.invitedBy],
    this[InvitationsTable.expiresAt]
)
