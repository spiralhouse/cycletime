package io.spiralhouse.cycletime.infrastructure.auth

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import io.spiralhouse.cycletime.web.page
import io.spiralhouse.cycletime.web.respondPage
import kotlinx.html.p
import kotlinx.html.pre
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

private const val DASHBOARD_COOKIE = "cycletime_local"

/** Cookies on localhost are shared by every port, so each server names its own. */
private fun dashboardCookieName(call: ApplicationCall): String {
    val port = call.request.header(HttpHeaders.Host).orEmpty().substringAfterLast(':', "")
    return if (port.isNotEmpty() && port.all(Char::isDigit)) "${DASHBOARD_COOKIE}_$port" else DASHBOARD_COOKIE
}

private fun ApplicationCall.dashboardCookie(): String? = request.cookies.rawCookies[dashboardCookieName(this)]

fun constantTimeEquals(one: String, other: String): Boolean =
    MessageDigest.isEqual(one.toByteArray(), other.toByteArray())

private fun ApplicationCall.bearerToken(): String? {
    val header = request.header(HttpHeaders.Authorization) ?: return null
    if (!header.startsWith("Bearer ", ignoreCase = true)) return null
    return header.substring("Bearer ".length).trim()
}

/** The token file's value, sent as `Authorization: Bearer`. */
class TokenAuthenticator(private val token: String) : RequestAuthenticator {
    init {
        require(token.length >= 32) { "The access token is too short to be safe" }
    }

    override suspend fun authenticate(call: ApplicationCall): Authenticated? {
        val presented = call.bearerToken() ?: return null
        return if (constantTimeEquals(presented, token)) Authenticated(Principal.local) else null
    }
}

/**
 * Signs a browser in to the local dashboard: the command line trades the token for a code that
 * works once, the browser trades the code for a signed cookie. Sessions that were signed out are
 * kept in [endedFile] until their cookie would have expired anyway.
 */
class DashboardSignIn(
    private val secret: String,
    private val timeProvider: TimeProvider,
    private val endedFile: Path
) : RequestAuthenticator {
    private val codes = ConcurrentHashMap<String, Long>()

    /** Session id to expiry. A file that exists but cannot be read stops the server. */
    private val ended = ConcurrentHashMap<String, Long>().apply {
        if (Files.exists(endedFile)) {
            Files.readAllLines(endedFile).forEach { line ->
                line.substringAfter(' ', "").toLongOrNull()?.let { put(line.substringBefore(' '), it) }
            }
        }
    }

    fun newCode(): String {
        val now = now()
        codes.values.removeIf { it < now }
        val code = LocalSecrets.randomHex(24)
        codes[code] = now + CODE_LIFE.inWholeSeconds
        return code
    }

    /** The cookie value for [code], or null if the code is unknown, used or old. */
    fun redeem(code: String): String? {
        val expires = codes.remove(code) ?: return null
        if (expires < now()) return null
        val session = "${now() + COOKIE_LIFE.inWholeSeconds}.${LocalSecrets.randomHex(16)}"
        return "$session.${sign(session)}"
    }

    /** Signs the browser holding [cookie] out: the value is refused from now on. */
    @Synchronized
    fun end(cookie: String) {
        val (id, until) = read(cookie) ?: return
        ended[id] = until
        ended.values.removeIf { it < now() }
        writePrivateFile(endedFile, ended.entries.joinToString("") { "${it.key} ${it.value}\n" })
    }

    /** The session id and expiry of a cookie this server signed and that has not expired. */
    private fun read(cookie: String): Pair<String, Long>? {
        val parts = cookie.split('.')
        if (parts.size != 3) return null
        val (expiry, id, signature) = parts
        val until = expiry.toLongOrNull() ?: return null
        val valid = until >= now() && constantTimeEquals(signature, sign("$expiry.$id"))
        return if (valid) id to until else null
    }

    override suspend fun authenticate(call: ApplicationCall): Authenticated? {
        val (id, _) = call.dashboardCookie()?.let(::read) ?: return null
        return if (ended.containsKey(id)) null else Authenticated(Principal.local, ambient = true)
    }

    private fun sign(session: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal("dashboard|$session".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun now(): Long = timeProvider.now().epochSeconds

    companion object {
        val CODE_LIFE = 5.minutes
        val COOKIE_LIFE = 7.days
    }
}

/** The routes behind `cycletime dashboard`, and signing out again. */
fun Application.installDashboardSignIn(signIn: DashboardSignIn) {
    routing {
        // Guarded like all of /api. Only the token may mint a code, not an existing cookie.
        post("/api/auth/codes") {
            if (call.bearerToken() == null) {
                call.respondText("The access token is required", status = HttpStatusCode.Forbidden)
            } else {
                call.respondText("""{"code":"${signIn.newCode()}"}""", ContentType.Application.Json)
            }
        }
        get("/auth/signin") {
            val cookie = call.request.queryParameters["code"]?.let(signIn::redeem)
            if (cookie == null) {
                val expired = page("This link no longer works") {
                    p { +"It has been used or has expired. For a new one, run this in a terminal:" }
                    pre { +"cycletime dashboard" }
                }
                call.respondPage(expired, HttpStatusCode.Unauthorized)
                return@get
            }
            val life = DashboardSignIn.COOKIE_LIFE.inWholeSeconds
            call.response.cookies.append(dashboardCookie(call, cookie, life))
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("Referrer-Policy", "no-referrer")
            call.respondRedirect("/dashboard")
        }
        // A POST, and SameSite=Strict, so that no other page can sign the browser out.
        post("/auth/logout") {
            // Public, so the gate has not checked: another port on localhost counts as the same site.
            if (call.request.header(HttpHeaders.Origin) != null && !sameOrigin(call)) {
                call.respondText("Cross-site request refused", status = HttpStatusCode.Forbidden)
                return@post
            }
            call.dashboardCookie()?.let(signIn::end)
            call.response.cookies.append(dashboardCookie(call, "", 0))
            call.respondRedirect("/login")
        }
    }
}

private fun dashboardCookie(call: ApplicationCall, value: String, maxAgeSeconds: Long) = Cookie(
    name = dashboardCookieName(call),
    value = value,
    path = "/",
    httpOnly = true,
    maxAge = maxAgeSeconds.toInt(),
    extensions = mapOf("SameSite" to "Strict")
)
