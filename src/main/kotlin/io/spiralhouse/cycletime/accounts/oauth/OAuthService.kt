package io.spiralhouse.cycletime.accounts.oauth

import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.OAuthClientsTable
import io.spiralhouse.cycletime.accounts.OAuthCodesTable
import io.spiralhouse.cycletime.accounts.OAuthGrantsTable
import io.spiralhouse.cycletime.accounts.OAuthTokensTable
import io.spiralhouse.cycletime.accounts.Secrets
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInSubQuery
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** An error in the terms of the OAuth specifications, safe to return to the client. */
class OAuthException(val error: String, val description: String) : RuntimeException(description)

data class OAuthClient(val clientId: String, val name: String, val redirectUris: List<String>) {
    fun accepts(redirectUri: String): Boolean = redirectUris.any { RedirectUris.matches(it, redirectUri) }
}

data class TokenPair(val accessToken: String, val refreshToken: String, val expiresInSeconds: Long, val scope: String)

/** What a person approved on the consent page. */
data class Approval(
    val client: OAuthClient,
    val userId: String,
    val teamId: String,
    val redirectUri: String,
    val codeChallenge: String
)

/**
 * The authorization server behind `/mcp`: public clients, authorization code with PKCE (S256 only),
 * short access tokens and rotating refresh tokens.
 *
 * @param resource the canonical URL of the MCP endpoint; every token is issued for it and nothing else
 */
class OAuthService(
    private val store: AccountsDb,
    val resource: String,
    private val fetcher: ClientMetadataFetcher
) {
    /** Dynamic client registration (RFC 7591), kept for clients without a metadata document. */
    suspend fun register(name: String?, redirectUris: List<String>): OAuthClient {
        if (redirectUris.isEmpty() || redirectUris.size > MAX_REDIRECTS ||
            !redirectUris.all(RedirectUris::isAllowed)
        ) {
            throw OAuthException("invalid_redirect_uri", "Redirect URIs must be https or a loopback http address")
        }
        val client = OAuthClient(
            "ctc-" + UUID.randomUUID(),
            name?.trim()?.filterNot { it.isISOControl() }?.take(200)?.ifEmpty { null } ?: "Unnamed client",
            redirectUris
        )
        store.tx {
            pruneUnusedClients()
            saveClient(client, "dcr", null)
        }
        return client
    }

    /** The client behind a client id: a registered one, or the document published at that URL. */
    suspend fun client(clientId: String): OAuthClient? {
        val cached = store.tx {
            OAuthClientsTable.selectAll().where { OAuthClientsTable.clientId eq clientId }.singleOrNull()
                ?.takeIf { row -> row[OAuthClientsTable.expiresAt]?.let { it > store.time.now() } ?: true }
                ?.let {
                    OAuthClient(clientId, it[OAuthClientsTable.name], it[OAuthClientsTable.redirectUris].lines())
                }
        }
        if (cached != null || !ClientDocuments.isDocumentUrl(clientId)) return cached
        val document = fetcher.fetch(clientId) ?: return null
        val client = OAuthClient(clientId, document.name, document.redirectUris)
        store.tx {
            OAuthClientsTable.deleteWhere { OAuthClientsTable.clientId eq clientId }
            saveClient(client, "cimd", store.time.now() + document.cacheFor)
        }
        return client
    }

    fun requireResource(requested: String?) {
        if (requested != null && canonical(requested) != canonical(resource)) {
            throw OAuthException("invalid_target", "This server only issues tokens for $resource")
        }
    }

    /** Records the approval and returns a single-use authorization code for it. */
    suspend fun authorize(approval: Approval): String = store.tx {
        AccountService.requireRole(approval.userId, approval.teamId)
        val grantId = UUID.randomUUID().toString()
        val now = store.time.now()
        OAuthGrantsTable.insert {
            it[id] = grantId
            it[clientId] = approval.client.clientId
            it[clientName] = approval.client.name
            it[userId] = approval.userId
            it[teamId] = approval.teamId
            it[resource] = this@OAuthService.resource
            it[scope] = SCOPE
            it[createdAt] = now
        }
        val code = Secrets.generate(Secrets.AUTH_CODE)
        OAuthCodesTable.insert {
            it[codeHash] = Secrets.hash(code)
            it[OAuthCodesTable.grantId] = grantId
            it[redirectUri] = approval.redirectUri
            it[codeChallenge] = approval.codeChallenge
            it[expiresAt] = now + CODE_TTL
        }
        store.audit(approval.teamId, approval.userId, "agent.authorize", approval.client.name)
        code
    }

    suspend fun exchangeCode(code: String, clientId: String, redirectUri: String, verifier: String): TokenPair {
        // Failures are returned, not thrown, so that revoking a replayed code's grant still commits.
        val result = store.tx {
            val hash = Secrets.hash(code)
            val row = (OAuthCodesTable innerJoin OAuthGrantsTable).selectAll()
                .where { OAuthCodesTable.codeHash eq hash }.singleOrNull() ?: return@tx null
            val grantId = row[OAuthGrantsTable.id]
            val first = OAuthCodesTable.update({
                (OAuthCodesTable.codeHash eq hash) and OAuthCodesTable.usedAt.isNull()
            }) { it[usedAt] = store.time.now() } == 1
            if (!first) {
                revokeGrant(grantId)
                return@tx null
            }
            val valid = row[OAuthCodesTable.expiresAt] > store.time.now() &&
                row[OAuthGrantsTable.revokedAt] == null &&
                row[OAuthGrantsTable.clientId] == clientId &&
                row[OAuthCodesTable.redirectUri] == redirectUri &&
                VERIFIER.matches(verifier) &&
                Secrets.constantTimeEquals(
                    Secrets.base64Url(Secrets.sha256(verifier)), row[OAuthCodesTable.codeChallenge]
                ) &&
                AccountService.roleOf(row[OAuthGrantsTable.userId], row[OAuthGrantsTable.teamId]) != null
            if (valid) issue(grantId) else null
        }
        return result ?: throw OAuthException("invalid_grant", "The authorization code is not valid")
    }

    /** The sign-in a refresh token or code was issued for, used or not; null for anything made up. */
    suspend fun grantOf(secret: String): String? = store.tx {
        val hash = Secrets.hash(secret)
        OAuthTokensTable.selectAll().where { OAuthTokensTable.tokenHash eq hash }
            .singleOrNull()?.get(OAuthTokensTable.grantId)
            ?: OAuthCodesTable.selectAll().where { OAuthCodesTable.codeHash eq hash }
                .singleOrNull()?.get(OAuthCodesTable.grantId)
    }

    /** Rotates a refresh token. Presenting one that was already rotated ends the whole sign-in. */
    suspend fun refresh(refreshToken: String, clientId: String): TokenPair {
        val result = store.tx {
            val hash = Secrets.hash(refreshToken)
            val row = (OAuthTokensTable innerJoin OAuthGrantsTable).selectAll()
                .where { (OAuthTokensTable.tokenHash eq hash) and (OAuthTokensTable.kind eq REFRESH) }
                .singleOrNull() ?: return@tx null
            if (row[OAuthGrantsTable.clientId] != clientId) return@tx null
            val grantId = row[OAuthGrantsTable.id]
            val first = OAuthTokensTable.update({
                (OAuthTokensTable.tokenHash eq hash) and OAuthTokensTable.usedAt.isNull()
            }) { it[usedAt] = store.time.now() } == 1
            if (!first) {
                revokeGrant(grantId)
                store.audit(row[OAuthGrantsTable.teamId], row[OAuthGrantsTable.userId], "agent.refresh_reuse",
                    row[OAuthGrantsTable.clientName])
                return@tx null
            }
            val valid = row[OAuthTokensTable.expiresAt] > store.time.now() &&
                row[OAuthGrantsTable.createdAt] + GRANT_LIFETIME > store.time.now() &&
                row[OAuthGrantsTable.revokedAt] == null &&
                AccountService.roleOf(row[OAuthGrantsTable.userId], row[OAuthGrantsTable.teamId]) != null
            if (valid) issue(grantId) else null
        }
        return result ?: throw OAuthException("invalid_grant", "The refresh token is not valid")
    }

    /** RFC 7009: revoking either token of a sign-in ends it. Unknown tokens are not an error. */
    suspend fun revoke(token: String, clientId: String): Unit = store.tx {
        val row = (OAuthTokensTable innerJoin OAuthGrantsTable).selectAll()
            .where { OAuthTokensTable.tokenHash eq Secrets.hash(token) }.singleOrNull()
        if (row != null && row[OAuthGrantsTable.clientId] == clientId) revokeGrant(row[OAuthGrantsTable.id])
    }

    private fun revokeGrant(grantId: String) {
        OAuthGrantsTable.update({ (OAuthGrantsTable.id eq grantId) and OAuthGrantsTable.revokedAt.isNull() }) {
            it[revokedAt] = store.time.now()
        }
    }

    private fun issue(grantId: String): TokenPair {
        val now = store.time.now()
        OAuthTokensTable.deleteWhere { (OAuthTokensTable.grantId eq grantId) and (expiresAt less now) }
        val access = Secrets.generate(Secrets.ACCESS_TOKEN)
        val refresh = Secrets.generate(Secrets.REFRESH_TOKEN)
        // Rotation keeps a sign-in going, but never past its lifetime.
        val end = OAuthGrantsTable.selectAll().where { OAuthGrantsTable.id eq grantId }
            .single()[OAuthGrantsTable.createdAt] + GRANT_LIFETIME
        val accessExpiry = minOf(now + ACCESS_TTL, end)
        listOf(Triple(access, "access", accessExpiry), Triple(refresh, REFRESH, minOf(now + REFRESH_TTL, end)))
            .forEach { (token, tokenKind, expiry) ->
                OAuthTokensTable.insert {
                    it[tokenHash] = Secrets.hash(token)
                    it[OAuthTokensTable.grantId] = grantId
                    it[kind] = tokenKind
                    it[expiresAt] = expiry
                }
            }
        return TokenPair(access, refresh, (accessExpiry - now).inWholeSeconds, SCOPE)
    }

    private fun saveClient(client: OAuthClient, source: String, expiry: kotlinx.datetime.Instant?) {
        OAuthClientsTable.insert {
            it[clientId] = client.clientId
            it[name] = client.name
            it[redirectUris] = client.redirectUris.joinToString("\n")
            it[origin] = source
            it[createdAt] = store.time.now()
            it[expiresAt] = expiry
        }
    }

    private fun pruneUnusedClients() {
        val cutoff = store.time.now() - UNUSED_CLIENT_TTL
        OAuthClientsTable.deleteWhere {
            (createdAt less cutoff) and (clientId notInSubQuery OAuthGrantsTable.select(OAuthGrantsTable.clientId))
        }
    }

    private fun canonical(value: String): String {
        val uri = runCatching { java.net.URI(value) }.getOrNull()
        if (uri?.host == null || uri.scheme == null) return value
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        val path = uri.rawPath.orEmpty().trimEnd('/')
        val fragment = uri.rawFragment?.let { "#$it" }.orEmpty()
        return "${uri.scheme.lowercase()}://${uri.host.lowercase()}$port$path$query$fragment"
    }

    companion object {
        const val SCOPE = "mcp"
        private const val REFRESH = "refresh"
        private const val MAX_REDIRECTS = 10
        private val CODE_TTL = 2.minutes
        val ACCESS_TTL = 1.hours
        val REFRESH_TTL = 30.days
        /** How long after signing in an agent must send its person through the browser again. */
        val GRANT_LIFETIME = 90.days
        private val UNUSED_CLIENT_TTL = 30.days
        private val VERIFIER = Regex("[A-Za-z0-9._~-]{43,128}")
    }
}
