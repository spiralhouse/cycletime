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
import io.spiralhouse.cycletime.web.page
import io.spiralhouse.cycletime.web.respondPage
import kotlinx.html.p
import kotlinx.html.pre
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

const val DASHBOARD_COOKIE = "cycletime_local"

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
 * works once, the browser trades the code for a signed cookie.
 */
class DashboardSignIn(
    private val secret: String,
    private val timeProvider: TimeProvider
) : RequestAuthenticator {
    private val codes = ConcurrentHashMap<String, Long>()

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
        val until = now() + COOKIE_LIFE.inWholeSeconds
        return "$until.${sign(until)}"
    }

    override suspend fun authenticate(call: ApplicationCall): Authenticated? {
        val value = call.request.cookies.rawCookies[DASHBOARD_COOKIE] ?: return null
        val until = value.substringBefore('.').toLongOrNull() ?: return null
        val valid = until >= now() && constantTimeEquals(value.substringAfter('.'), sign(until))
        return if (valid) Authenticated(Principal.local, ambient = true) else null
    }

    private fun sign(until: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal("dashboard|$until".toByteArray()).joinToString("") { "%02x".format(it) }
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
            call.response.cookies.append(dashboardCookie(cookie, DashboardSignIn.COOKIE_LIFE.inWholeSeconds))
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
            call.response.cookies.append(dashboardCookie("", 0))
            call.respondRedirect("/login")
        }
    }
}

private fun dashboardCookie(value: String, maxAgeSeconds: Long) = Cookie(
    name = DASHBOARD_COOKIE,
    value = value,
    path = "/",
    httpOnly = true,
    maxAge = maxAgeSeconds.toInt(),
    extensions = mapOf("SameSite" to "Strict")
)
