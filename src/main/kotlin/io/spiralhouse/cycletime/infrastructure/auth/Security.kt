package io.spiralhouse.cycletime.infrastructure.auth

import io.spiralhouse.cycletime.infrastructure.http.answerUnlessGone
import io.ktor.http.decodeURLPart
import java.util.concurrent.CopyOnWriteArrayList
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.application.context.ownedSessionName
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import kotlinx.coroutines.withContext

/**
 * A successful sign-in.
 *
 * @property ambient true when the browser attaches the credential by itself (a cookie),
 *   so writes must also prove they come from our own pages
 */
data class Authenticated(val principal: Principal, val ambient: Boolean = false)

/** What ends the agent sessions of a user who signs out everywhere; set by what keeps them. */
fun interface SignedOutEverywhere {
    suspend fun endSessions(userId: String)
}

val SignedOutEverywhereKey = AttributeKey<SignedOutEverywhere>("cycletime.signed-out-everywhere")

/** One way of signing in. Returns null when the call does not carry this kind of credential. */
fun interface RequestAuthenticator {
    suspend fun authenticate(call: ApplicationCall): Authenticated?
}

/**
 * Who may call what. Every path needs a sign-in unless it is listed as public, so a route
 * added later is closed until somebody opens it on purpose.
 */
class Security(val mode: RunMode) {
    private val authenticators = mutableListOf<RequestAuthenticator>()
    private val publicExact = mutableSetOf("/health", "/login")
    private val publicPrefixes = mutableListOf("/auth/")

    /** Host names (without port) a request may be addressed to; null accepts any. */
    var allowedHosts: Set<String>? = null

    /** Where a browser that asks for a page without being signed in is sent. */
    var signInPage: suspend (ApplicationCall) -> String = { "/login" }

    /** The `WWW-Authenticate` value sent with a 401. */
    var challenge: (ApplicationCall) -> String = { "Bearer realm=\"cycletime\"" }

    /** Whether this caller may read /metrics, which describes the whole server. */
    var mayReadMetrics: (ApplicationCall) -> Boolean = { true }

    /** The address that per-caller limits count against. */
    var clientAddress: (ApplicationCall) -> String = { it.request.origin.remoteAddress }

    /** Called for every authenticated request. */
    var onActivity: () -> Unit = {}

    fun addAuthenticator(authenticator: RequestAuthenticator) {
        authenticators += authenticator
    }

    fun allowPublic(path: String) {
        publicExact += path
    }

    /** [prefix] must end in `/`, so that `/oauth/` cannot also open `/oauthfoo`. */
    fun allowPublicPrefix(prefix: String) {
        require(prefix.length > 1 && prefix.startsWith("/") && prefix.endsWith("/")) {
            "A public prefix must look like /name/, not $prefix"
        }
        publicPrefixes += prefix
    }

    fun isPublic(path: String): Boolean =
        path in publicExact || publicPrefixes.any { path.startsWith(it) } || webhook(path) != null

    /** A path other services post signed messages to. Declare one with `Route.webhook`. */
    class Webhook(private val segments: List<String?>, val looksSigned: (ApplicationCall) -> Boolean) {
        fun matches(path: List<String>) =
            path.size == segments.size && segments.indices.all { segments[it] == null || segments[it] == path[it] }
    }

    private val webhooks = CopyOnWriteArrayList<Webhook>()

    /** [route] is a route's own description, such as `/webhooks/sync/{id}/(method:POST)`. */
    fun addWebhook(route: String, looksSigned: (ApplicationCall) -> Boolean) {
        val segments = route.split('/').filter { it.isNotEmpty() && !it.startsWith("(") }
        require(segments.isNotEmpty()) { "A webhook needs a path of its own" }
        webhooks += Webhook(segments.map { segment -> segment.takeUnless { it.startsWith("{") } }, looksSigned)
    }

    /** The webhook at [path], read the way routing reads it: empty segments dropped, the rest decoded. */
    fun webhook(path: String): Webhook? {
        if (webhooks.isEmpty()) return null
        val segments = path.split('/').filter { it.isNotEmpty() }
            .map { runCatching { it.decodeURLPart() }.getOrDefault(it) }
        return webhooks.firstOrNull { it.matches(segments) }
    }

    suspend fun authenticate(call: ApplicationCall): Authenticated? =
        authenticators.firstNotNullOfOrNull { it.authenticate(call) }
}

private val SecurityKey = AttributeKey<Security>("cycletime.security")
private val PrincipalKey = AttributeKey<Principal>("cycletime.principal")

val Application.security: Security get() = attributes[SecurityKey]

/** Null only in tests that assemble routes without the gate. */
val Application.securityOrNull: Security? get() = attributes.getOrNull(SecurityKey)

/** The signed-in caller, or null on a public path. */
val ApplicationCall.signedIn: Principal? get() = attributes.getOrNull(PrincipalKey)

private const val MAX_WORKSPACE_HEADER = 8_192
private const val MAX_WORKSPACE_PATH = 4_096
private val CLIENT_SESSION = Regex("[A-Za-z0-9._:-]{1,128}")
private val SAFE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

/** Puts the sign-in gate in front of every route and sets the [RequestContext]. */
fun Application.installSecurity(security: Security) {
    attributes.put(SecurityKey, security)
    intercept(ApplicationCallPipeline.Plugins) {
        val hosts = security.allowedHosts
        if (hosts != null && hostName(call.request.header(HttpHeaders.Host)) !in hosts) {
            call.refuse(HttpStatusCode.Forbidden, "Host not allowed")
            return@intercept finish()
        }
        // Paths are matched as sent: an encoded or doubled slash never makes a path public.
        if (security.isPublic(call.request.path())) return@intercept

        val signIn = security.authenticate(call)
        if (signIn == null) {
            if (wantsPage(call)) {
                answerUnlessGone { call.respondRedirect(security.signInPage(call)) }
            } else {
                call.response.header(HttpHeaders.WWWAuthenticate, security.challenge(call))
                call.refuse(HttpStatusCode.Unauthorized, "Authentication required")
            }
            return@intercept finish()
        }
        if (signIn.ambient && call.request.httpMethod !in SAFE_METHODS && !sameOrigin(call)) {
            call.refuse(HttpStatusCode.Forbidden, "Cross-site request refused")
            return@intercept finish()
        }

        val workspace = call.request.header("X-CycleTime-Workspace")
        val clientSession = call.request.header("X-CycleTime-Client-Session")
        val decoded = workspace?.let { decodeWorkspace(it) }
        if ((workspace != null && decoded == null) ||
            (clientSession != null && !CLIENT_SESSION.matches(clientSession))
        ) {
            call.refuse(HttpStatusCode.BadRequest, "Invalid X-CycleTime header")
            return@intercept finish()
        }

        security.onActivity()
        call.attributes.put(PrincipalKey, signIn.principal)
        val session = ownSession(signIn, clientSession, call.request.header("Mcp-Session-Id"))
        val context = RequestContext(signIn.principal, decoded, session, browserSession = signIn.ambient)
        withContext(context) { proceed() }
    }
}

/**
 * The name claims are held under. Session ids are chosen or repeated by the caller, so only the
 * local token, whose holder owns everything anyway, is taken at its word. For anyone else the
 * name starts with their own user id: naming another's session gets them a session of their own.
 */
private fun ownSession(signIn: Authenticated, clientSession: String?, mcpSession: String?): String? {
    if (signIn.principal.isLocalOwner && !signIn.ambient) return clientSession
    val userId = signIn.principal.userId
    return clientSession?.let { ownedSessionName(userId, it, plain = false) }
        ?: mcpSession?.let { ownedSessionName(userId, it, plain = true) }
}

private fun decodeWorkspace(header: String): String? {
    if (header.isEmpty() || header.length > MAX_WORKSPACE_HEADER) return null
    val path = runCatching { header.decodeURLPart() }.getOrNull() ?: return null
    return path.takeIf { it.length <= MAX_WORKSPACE_PATH && it.none(Char::isISOControl) }
}

/** `localhost:123` to `localhost`, `[::1]:123` to `[::1]`. */
internal fun hostName(header: String?): String {
    val host = header.orEmpty().trim().lowercase()
    return if (host.startsWith("[")) host.substringBefore("]") + "]" else host.substringBefore(":")
}

internal fun sameOrigin(call: ApplicationCall): Boolean {
    val origin = call.request.header(HttpHeaders.Origin) ?: return false
    val host = call.request.header(HttpHeaders.Host) ?: return false
    return origin == "http://$host" || origin == "https://$host"
}

private fun wantsPage(call: ApplicationCall): Boolean {
    val path = call.request.path()
    return call.request.httpMethod == HttpMethod.Get &&
        (path == "/" || path == "/dashboard" || path.startsWith("/dashboard/")) &&
        call.request.header(HttpHeaders.Accept)?.contains("text/html") == true
}

private suspend fun ApplicationCall.refuse(status: HttpStatusCode, message: String) = answerUnlessGone {
    respondText("""{"error":"$message"}""", io.ktor.http.ContentType.Application.Json, status)
}
