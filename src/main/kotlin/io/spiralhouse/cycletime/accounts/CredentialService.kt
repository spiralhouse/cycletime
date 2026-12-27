package io.spiralhouse.cycletime.accounts

import io.spiralhouse.cycletime.application.context.Principal
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/** Browser sessions, personal access tokens, and the check of the bearer token on an agent request. */
class CredentialService(private val store: AccountsDb) {

    /** A new server-side session. Signing in always creates one; a session id is never reused. */
    suspend fun startSession(userId: String): String = store.tx {
        val id = Secrets.generate(Secrets.WEB_SESSION)
        val now = store.time.now()
        WebSessionsTable.deleteWhere { WebSessionsTable.userId eq userId and (WebSessionsTable.expiresAt less now) }
        WebSessionsTable.insert {
            it[idHash] = Secrets.hash(id)
            it[WebSessionsTable.userId] = userId
            it[createdAt] = now
            it[expiresAt] = now + SESSION_TTL
        }
        id
    }

    suspend fun sessionUser(sessionId: String): User? = store.tx {
        val row = (WebSessionsTable innerJoin UsersTable).selectAll()
            .where { WebSessionsTable.idHash eq Secrets.hash(sessionId) }
            .singleOrNull()
        row?.takeIf { it[WebSessionsTable.expiresAt] > store.time.now() }?.toUser()
    }

    suspend fun endSession(sessionId: String): Unit = store.tx {
        WebSessionsTable.deleteWhere { idHash eq Secrets.hash(sessionId) }
        Unit
    }

    /**
     * Ends every browser session and every agent sign-in of this user. Personal access tokens are
     * separate credentials and are revoked one by one.
     */
    suspend fun signOutEverywhere(userId: String): Unit = store.tx {
        WebSessionsTable.deleteWhere { WebSessionsTable.userId eq userId }
        OAuthGrantsTable.update({ (OAuthGrantsTable.userId eq userId) and OAuthGrantsTable.revokedAt.isNull() }) {
            it[revokedAt] = store.time.now()
        }
        store.audit(null, userId, "user.sign_out_everywhere")
    }

    /** Returns the token's record and its secret. The secret is not stored and cannot be shown again. */
    suspend fun createToken(userId: String, teamId: String, name: String, ttlDays: Int?): Pair<ApiToken, String> {
        val clean = AccountService.validName(name, "Token name")
        if (ttlDays != null && ttlDays !in 1..MAX_TOKEN_DAYS) {
            throw AccountException.invalid("Token lifetime must be 1 to $MAX_TOKEN_DAYS days")
        }
        return store.tx {
            AccountService.requireRole(userId, teamId)
            val secret = Secrets.generate(Secrets.API_TOKEN)
            val now = store.time.now()
            val token = ApiToken(
                UUID.randomUUID().toString(), teamId, userId, clean, now, ttlDays?.let { now + it.days }, null, null
            )
            ApiTokensTable.insert {
                it[id] = token.id
                it[ApiTokensTable.teamId] = teamId
                it[ApiTokensTable.userId] = userId
                it[ApiTokensTable.name] = clean
                it[tokenHash] = Secrets.hash(secret)
                it[createdAt] = now
                it[expiresAt] = token.expiresAt
            }
            store.audit(teamId, userId, "token.create", clean)
            token to secret
        }
    }

    /** The actor's own tokens; owners and admins see the whole team's. */
    suspend fun tokens(actorId: String, teamId: String): List<ApiToken> = store.tx {
        val role = AccountService.requireRole(actorId, teamId)
        ApiTokensTable.selectAll()
            .where { (ApiTokensTable.teamId eq teamId) and ApiTokensTable.revokedAt.isNull() }
            .orderBy(ApiTokensTable.createdAt, SortOrder.DESC)
            .map { it.toApiToken() }
            .filter { role != Role.MEMBER || it.userId == actorId }
    }

    suspend fun revokeToken(actorId: String, teamId: String, tokenId: String): Unit = store.tx {
        val role = AccountService.requireRole(actorId, teamId)
        val token = ApiTokensTable.selectAll()
            .where { (ApiTokensTable.id eq tokenId) and (ApiTokensTable.teamId eq teamId) }
            .singleOrNull()?.toApiToken()
        val ownerRole = token?.let { AccountService.roleOf(it.userId, teamId) }
        val allowed = token != null &&
            (token.userId == actorId || (ownerRole != null && role.canManage(ownerRole)))
        if (!allowed) throw AccountException.notFound("Token")
        ApiTokensTable.update({ ApiTokensTable.id eq tokenId }) { it[revokedAt] = store.time.now() }
        store.audit(teamId, actorId, "token.revoke", token!!.name)
    }

    /**
     * Who a bearer token acts for, or null when it is unknown, expired, revoked, issued for another
     * [resource], or its user has left the team. The principal is limited to the token's one team.
     */
    suspend fun authenticate(bearer: String, resource: String): Principal? = when {
        bearer.startsWith(Secrets.API_TOKEN) -> byApiToken(bearer)
        bearer.startsWith(Secrets.ACCESS_TOKEN) -> byAccessToken(bearer, resource)
        else -> null
    }

    private suspend fun byApiToken(secret: String): Principal? = store.tx {
        val row = (ApiTokensTable innerJoin UsersTable).selectAll()
            .where { ApiTokensTable.tokenHash eq Secrets.hash(secret) }
            .singleOrNull() ?: return@tx null
        val token = row.toApiToken()
        val now = store.time.now()
        val live = token.revokedAt == null && (token.expiresAt == null || token.expiresAt > now) &&
            AccountService.roleOf(token.userId, token.teamId) != null
        if (!live) return@tx null
        if (token.lastUsedAt == null || now - token.lastUsedAt > LAST_USED_PRECISION) {
            ApiTokensTable.update({ ApiTokensTable.id eq token.id }) { it[lastUsedAt] = now }
        }
        principal(row.toUser(), token.teamId)
    }

    private suspend fun byAccessToken(secret: String, resource: String): Principal? = store.tx {
        val row = (OAuthTokensTable innerJoin OAuthGrantsTable innerJoin UsersTable).selectAll()
            .where { (OAuthTokensTable.tokenHash eq Secrets.hash(secret)) and (OAuthTokensTable.kind eq "access") }
            .singleOrNull() ?: return@tx null
        val now = store.time.now()
        val teamId = row[OAuthGrantsTable.teamId]
        val live = row[OAuthTokensTable.expiresAt] > now && row[OAuthGrantsTable.revokedAt] == null &&
            row[OAuthGrantsTable.resource] == resource &&
            AccountService.roleOf(row[OAuthGrantsTable.userId], teamId) != null
        if (!live) return@tx null
        val lastUsed = row[OAuthGrantsTable.lastUsedAt]
        if (lastUsed == null || now - lastUsed > LAST_USED_PRECISION) {
            OAuthGrantsTable.update({ OAuthGrantsTable.id eq row[OAuthGrantsTable.id] }) { it[lastUsedAt] = now }
        }
        principal(row.toUser(), teamId)
    }

    private fun principal(user: User, teamId: String) =
        Principal(user.id, user.displayName, setOf(teamId), isLocalOwner = false)

    companion object {
        val SESSION_TTL = 7.days
        private val LAST_USED_PRECISION = 1.minutes
        const val MAX_TOKEN_DAYS = 365
    }
}

private fun ResultRow.toApiToken() = ApiToken(
    this[ApiTokensTable.id],
    this[ApiTokensTable.teamId],
    this[ApiTokensTable.userId],
    this[ApiTokensTable.name],
    this[ApiTokensTable.createdAt],
    this[ApiTokensTable.expiresAt],
    this[ApiTokensTable.lastUsedAt],
    this[ApiTokensTable.revokedAt]
)
