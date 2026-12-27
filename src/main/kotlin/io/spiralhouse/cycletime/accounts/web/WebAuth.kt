package io.spiralhouse.cycletime.accounts.web

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.uri
import io.ktor.server.response.respondRedirect
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.CredentialService
import io.spiralhouse.cycletime.accounts.Secrets
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.User

/** The signed-in person behind a browser request, with the CSRF token their forms must carry. */
data class SignedIn(val user: User, val sessionId: String, val csrf: String)

/** Browser session cookie and form protection for the team server's pages. */
class WebAuth(private val config: TeamModeConfig, private val credentials: CredentialService) {
    // The __Host- prefix stops a sibling subdomain from planting a cookie of the same name.
    private val sessionCookie = if (config.secureCookies) "__Host-ct_session" else "ct_session"
    private val stateCookie = if (config.secureCookies) "__Host-ct_signin" else "ct_signin"

    private fun cookie(name: String, value: String, maxAge: Long) = Cookie(
        name = name,
        value = value,
        maxAge = maxAge.toInt(),
        path = "/",
        secure = config.secureCookies,
        httpOnly = true,
        extensions = mapOf("SameSite" to "Lax")
    )

    suspend fun current(call: ApplicationCall): SignedIn? {
        val sessionId = call.request.cookies[sessionCookie] ?: return null
        val user = credentials.sessionUser(sessionId) ?: return null
        return SignedIn(user, sessionId, csrfFor(sessionId))
    }

    /** The signed-in person, or null after sending the browser to sign in and back here. */
    suspend fun requireSignedIn(call: ApplicationCall, returnTo: String = call.request.uri): SignedIn? {
        current(call)?.let { return it }
        call.respondRedirect(URLBuilder("${config.baseUrl}/sign-in").apply {
            parameters.append("return_to", safeReturnTo(returnTo))
        }.buildString())
        return null
    }

    /**
     * The person and form fields of a POST from one of our own pages. A request without a session, with
     * a wrong CSRF token or from another origin is refused.
     */
    suspend fun form(call: ApplicationCall): Pair<SignedIn, Parameters> {
        val signedIn = current(call) ?: throw AccountException.forbidden("Sign in again, then retry")
        val origin = call.request.headers[HttpHeaders.Origin]
        val fields = call.receiveParameters()
        val tokenOk = Secrets.constantTimeEquals(fields[CSRF_FIELD].orEmpty(), signedIn.csrf)
        // "Referrer-Policy: no-referrer" makes browsers send "null" for same-origin form posts.
        val originOk = origin == null || origin == "null" || origin.lowercase() == config.baseUrl
        if (!tokenOk || !originOk) throw AccountException.forbidden("This form has expired. Reload the page and retry")
        return signedIn to fields
    }

    suspend fun signedIn(call: ApplicationCall, user: User) {
        call.request.cookies[sessionCookie]?.let { credentials.endSession(it) }
        val sessionId = credentials.startSession(user.id)
        call.response.cookies.append(
            cookie(sessionCookie, sessionId, CredentialService.SESSION_TTL.inWholeSeconds)
        )
    }

    suspend fun signOut(call: ApplicationCall) {
        call.request.cookies[sessionCookie]?.let { credentials.endSession(it) }
        call.response.cookies.append(cookie(sessionCookie, "", 0))
    }

    /** Starts the GitHub round trip and returns the state to send along. */
    fun beginSignIn(call: ApplicationCall, returnTo: String): String {
        val state = Secrets.generate("")
        val payload = "$state ${Secrets.base64Url(safeReturnTo(returnTo).toByteArray())}"
        call.response.cookies.append(cookie(stateCookie, "$payload ${sign("state:$payload")}", STATE_SECONDS))
        return state
    }

    /** The page to return to, if [state] is the one this browser was given; otherwise null. */
    fun finishSignIn(call: ApplicationCall, state: String): String? {
        val parts = call.request.cookies[stateCookie]?.split(' ') ?: return null
        call.response.cookies.append(cookie(stateCookie, "", 0))
        if (parts.size != 3) return null
        val (expected, encodedReturn, signature) = parts
        val genuine = Secrets.constantTimeEquals(signature, sign("state:$expected $encodedReturn"))
        if (!genuine || !Secrets.constantTimeEquals(expected, state)) return null
        return safeReturnTo(java.util.Base64.getUrlDecoder().decode(encodedReturn).decodeToString())
    }

    private fun csrfFor(sessionId: String) = sign("csrf:$sessionId")

    private fun sign(value: String) = Secrets.hmacHex(config.sessionSecret, value)

    companion object {
        private const val STATE_SECONDS = 600L

        /** Only a path on this server may follow sign-in; anything else goes to the account page. */
        fun safeReturnTo(value: String?): String {
            val safe = value != null && value.startsWith("/") && !value.startsWith("//") &&
                value.none { it == '\\' || it.isISOControl() }
            return if (safe) value!! else "/account"
        }
    }
}
