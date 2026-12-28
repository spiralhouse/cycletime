package io.spiralhouse.cycletime.accounts

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import java.security.MessageDigest
import io.spiralhouse.cycletime.accounts.oauth.ClientMetadataFetcher
import io.spiralhouse.cycletime.accounts.oauth.HttpClientMetadataFetcher
import io.spiralhouse.cycletime.accounts.oauth.OAuthService
import io.spiralhouse.cycletime.accounts.oauth.bearerChallenge
import io.spiralhouse.cycletime.accounts.oauth.oauthRoutes
import io.spiralhouse.cycletime.accounts.web.GitHubIdentity
import io.spiralhouse.cycletime.accounts.web.WebAuth
import io.spiralhouse.cycletime.accounts.web.accountRoutes
import io.spiralhouse.cycletime.accounts.web.clientAddress
import io.spiralhouse.cycletime.accounts.web.signInRoutes
import io.spiralhouse.cycletime.billing.BillingService
import io.spiralhouse.cycletime.billing.StripeClient
import io.spiralhouse.cycletime.billing.StripeSettings
import io.spiralhouse.cycletime.billing.StripeWebhook
import io.spiralhouse.cycletime.billing.TeamExport
import io.spiralhouse.cycletime.billing.billingRoutes
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.RequestAuthenticator
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.application.context.Principal
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory

/**
 * Everything a team server adds: the account, OAuth and billing services, how requests are
 * authenticated, and the routes. Built by `installTeamMode`, and by tests with a fake GitHub and a
 * fake Stripe.
 */
class TeamServer(
    private val config: TeamModeConfig,
    database: Database,
    time: TimeProvider,
    private val identity: GitHubIdentity,
    stripe: StripeSettings? = null,
    stripeClient: StripeClient? = stripe?.let { StripeClient(it.secretKey) },
    fetcher: ClientMetadataFetcher = HttpClientMetadataFetcher(allowedHosts = config.clientMetadataHosts)
) {
    private val store = AccountsDb(database, time)

    val billing = BillingService(store, stripeClient, stripe?.testMode ?: true, config.baseUrl)
    val accounts = AccountService(store, billing, config.teamCreators)
    val credentials = CredentialService(store)
    val oauth = OAuthService(store, config.mcpResource, fetcher)

    private val webhook = stripe?.let { StripeWebhook(store, billing, it) }
    private val auth = WebAuth(config, credentials)

    private val signInLimit = RateLimiter(time, SIGN_IN_PER_MINUTE)
    private val oauthLimit = RateLimiter(time, OAUTH_PER_MINUTE)
    private val registrationLimit = RateLimiter(time, REGISTRATIONS_PER_MINUTE)

    /**
     * Agents present a bearer token; browsers the session cookie. A person who belongs to no team is
     * treated as not signed in, so they reach nothing behind the sign-in gate.
     */
    private suspend fun authenticate(call: ApplicationCall): Authenticated? {
        val header = call.request.headers[HttpHeaders.Authorization]
        if (header != null) {
            // A rejected token never falls back to the cookie.
            val token = BEARER.matchEntire(header.trim())?.groupValues?.get(1) ?: return null
            return credentials.authenticate(token, config.mcpResource)?.let { Authenticated(it) }
        }
        val user = auth.current(call)?.user ?: return null
        val teams = accounts.teamsOf(user.id).map { it.team.id }.toSet()
        if (teams.isEmpty()) return null
        return Authenticated(Principal(user.id, user.displayName, teams, isLocalOwner = false), ambient = true)
    }

    fun secure(security: Security) {
        if (config.secureCookies && !config.trustProxy) {
            // This server speaks plain HTTP, so an https address means something in front of it.
            LoggerFactory.getLogger(TeamServer::class.java).warn(
                "CYCLETIME_BASE_URL is https but CYCLETIME_TRUST_PROXY is not true: behind a proxy, all " +
                    "callers share one rate limit. Set it if your proxy adds X-Forwarded-For."
            )
        }
        security.addAuthenticator(RequestAuthenticator(::authenticate))
        security.clientAddress = { it.clientAddress(config) }
        security.challenge = { call ->
            bearerChallenge(config, invalidToken = call.request.headers[HttpHeaders.Authorization] != null)
        }
        // These check who is asking themselves; everything else stays behind the gate.
        listOf("/sign-in", "/sign-out", "/sign-out-everywhere", "/account", "/teams", "/billing/webhook")
            .forEach(security::allowPublic)
        listOf("/sign-in/", "/teams/", "/invite/", "/oauth/", "/.well-known/")
            .forEach(security::allowPublicPrefix)

        // Metrics cover every team, so no member reads them: only whoever holds the operator's token.
        security.allowPublic("/metrics")
        security.mayReadMetrics = { call ->
            val expected = config.metricsToken?.let { "Bearer $it".toByteArray() }
            val sent = call.request.headers[HttpHeaders.Authorization].orEmpty().toByteArray()
            expected != null && MessageDigest.isEqual(sent, expected)
        }
    }

    fun routes(route: Route) = with(route) {
        signInRoutes(config, identity, accounts, credentials, auth, signInLimit)
        accountRoutes(config, accounts, credentials, auth)
        oauthRoutes(config, oauth, accounts, auth, oauthLimit, registrationLimit)
        billingRoutes(billing, webhook, TeamExport(store), accounts, auth)
    }

    private companion object {
        val BEARER = Regex("(?i)bearer +([^ ]+)")
        const val SIGN_IN_PER_MINUTE = 30

        // Generous: a whole office can share one address, and each agent session refreshes its own token.
        const val OAUTH_PER_MINUTE = 120
        const val REGISTRATIONS_PER_MINUTE = 10
    }
}
