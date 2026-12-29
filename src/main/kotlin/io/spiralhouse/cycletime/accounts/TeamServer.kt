package io.spiralhouse.cycletime.accounts

import com.sun.management.UnixOperatingSystemMXBean
import io.ktor.server.request.uri
import io.ktor.http.encodeURLParameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.Route
import java.security.MessageDigest
import java.nio.file.Path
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
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.infrastructure.http.heldRequestBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory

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
    fetcher: ClientMetadataFetcher = HttpClientMetadataFetcher(allowedHosts = config.clientMetadataHosts),
    /** How many requests are worked on at once; see [limitWork]. */
    val gate: WorkGate = WorkGate(config.concurrentRequests),
    /** Where team exports are written while they are downloaded. */
    exportFolder: Path? = null
) {
    private val store = AccountsDb(database, time)

    val billing = BillingService(store, stripeClient, stripe?.testMode ?: true, config.baseUrl)
    val accounts = AccountService(store, billing, config.teamCreators)
    val credentials = CredentialService(store)
    val oauth = OAuthService(store, config.mcpResource, fetcher)

    val export = TeamExport(store, exportFolder)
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

    /**
     * For a browser asking for a dashboard page: sign-in, which leads back there. Someone signed in
     * already is in no team yet, and would only be asked to sign in again and again.
     */
    private suspend fun signInPage(call: ApplicationCall): String {
        if (auth.current(call) != null) return "/account"
        val asked = if (call.request.path() == "/") "/dashboard" else call.request.uri
        return "/sign-in?return_to=${asked.encodeURLParameter()}"
    }

    fun secure(security: Security) {
        val system = ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean
        config.startWarnings(system?.maxFileDescriptorCount)
            .forEach { LoggerFactory.getLogger(TeamServer::class.java).warn(it) }
        security.addAuthenticator(RequestAuthenticator(::authenticate))
        security.clientAddress = { it.clientAddress(config) }
        security.signInPage = ::signInPage
        security.challenge = { call ->
            bearerChallenge(config, invalidToken = call.request.headers[HttpHeaders.Authorization] != null)
        }
        // These check who is asking themselves; everything else stays behind the gate.
        listOf("/sign-in", "/sign-out", "/sign-out-everywhere", "/account", "/teams")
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

    /**
     * Puts signed-in requests through the [WorkGate]. Sign-in pages, files, /health and webhooks are
     * not behind the sign-in gate and so not counted; nor are GET /mcp, which only says that there is
     * no stream, and the messages an agent connects with, because Claude Code gives up on a server that
     * refuses one of those.
     */
    fun limitWork(application: Application) {
        application.intercept(ApplicationCallPipeline.Plugins) {
            val person = call.signedIn?.userId ?: return@intercept
            if (call.request.path() == "/mcp" && !carriesWork(call)) return@intercept
            if (!gate.serve(call, person) { proceed() }) finish()
        }
        application.sendPipeline.intercept(ApplicationSendPipeline.After) { call.leaveWorkPlace() }
    }

    /** Of what goes to /mcp, only calling a tool and reading a resource load a team's data. */
    private fun carriesWork(call: ApplicationCall): Boolean {
        if (call.request.httpMethod == HttpMethod.Get) return false
        val body = call.heldRequestBody?.takeIf { it.size in 1..SMALL_MESSAGE } ?: return true
        val message = runCatching { Json.parseToJsonElement(body.decodeToString()) }.getOrNull()
        val method = ((message as? JsonObject)?.get("method") as? JsonPrimitive)?.content ?: return true
        return method == "tools/call" || method == "resources/read"
    }

    fun routes(route: Route) = with(route) {
        signInRoutes(config, identity, accounts, credentials, auth, signInLimit)
        accountRoutes(config, accounts, credentials, auth)
        oauthRoutes(config, oauth, accounts, auth, oauthLimit, registrationLimit)
        billingRoutes(billing, webhook, export, accounts, auth, gate)
    }

    private companion object {
        val BEARER = Regex("(?i)bearer +([^ ]+)")
        const val SMALL_MESSAGE = 4096
        const val SIGN_IN_PER_MINUTE = 30

        // Generous: a whole office can share one address, and each agent session refreshes its own token.
        const val OAUTH_PER_MINUTE = 120
        const val REGISTRATIONS_PER_MINUTE = 10
    }
}
