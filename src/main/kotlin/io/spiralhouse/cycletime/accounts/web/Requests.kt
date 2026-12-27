package io.spiralhouse.cycletime.accounts.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.respond
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import kotlinx.html.a
import kotlinx.html.p

/** The address rate limits count against. */
fun ApplicationCall.clientAddress(config: TeamModeConfig): String {
    // Only the last entry was added by our proxy; earlier ones are whatever the caller sent.
    val forwarded = if (config.trustProxy) {
        request.headers.getAll(HttpHeaders.XForwardedFor)?.lastOrNull()?.substringAfterLast(',')?.trim()
    } else {
        null
    }
    return forwarded?.takeIf { it.isNotEmpty() } ?: request.origin.remoteAddress
}

fun AccountException.Kind.status(): HttpStatusCode = when (this) {
    AccountException.Kind.NOT_FOUND -> HttpStatusCode.NotFound
    AccountException.Kind.FORBIDDEN -> HttpStatusCode.Forbidden
    AccountException.Kind.CONFLICT -> HttpStatusCode.Conflict
    AccountException.Kind.INVALID -> HttpStatusCode.BadRequest
}

/** Runs a page handler and turns a refused request into a readable page. */
suspend fun ApplicationCall.handlingAccountErrors(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: AccountException) {
        respondPage(
            page("That did not work") {
                notice(e.message.orEmpty(), warn = true)
                p { a(href = "/account") { +"Back to your teams" } }
            },
            e.kind.status()
        )
    }
}

/** The redirect that follows a form post: the browser fetches [location] with GET. */
suspend fun ApplicationCall.seeOther(location: String) {
    response.headers.append(HttpHeaders.Location, location)
    respond(HttpStatusCode.SeeOther, "")
}
