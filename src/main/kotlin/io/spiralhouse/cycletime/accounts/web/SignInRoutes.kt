package io.spiralhouse.cycletime.accounts.web

import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.infrastructure.auth.SignedOutEverywhereKey
import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.CredentialService
import io.spiralhouse.cycletime.accounts.RateLimiter
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.infrastructure.auth.AuthenticationException
import kotlinx.html.a
import kotlinx.html.p
import org.slf4j.LoggerFactory
import kotlinx.coroutines.withContext

fun Route.signInRoutes(
    config: TeamModeConfig,
    identity: GitHubIdentity,
    accounts: AccountService,
    credentials: CredentialService,
    auth: WebAuth,
    limiter: RateLimiter
) {
    val logger = LoggerFactory.getLogger("SignIn")

    get("/sign-in") {
        val returnTo = WebAuth.safeReturnTo(call.request.queryParameters["return_to"])
        call.respondPage(
            page("Sign in to CycleTime") {
                p { +"Your team's projects are on this server. CycleTime reads only your public GitHub profile." }
                p {
                    a(href = "/sign-in/github?return_to=${returnTo.encodeURLParameter()}", classes = "button") {
                        +"Sign in with GitHub"
                    }
                }
            }
        )
    }

    get("/sign-in/github") {
        val state = auth.beginSignIn(call, call.request.queryParameters["return_to"] ?: "/account")
        call.respondRedirect(identity.authorizeUrl(state))
    }

    get("/sign-in/callback") {
        fun failed(reason: String) = page("Sign in failed") {
            notice(reason, warn = true)
            p { a(href = "/sign-in") { +"Try again" } }
        }
        if (!limiter.allow("sign-in:" + call.clientAddress(config))) {
            call.respondPage(failed("Too many attempts. Wait a minute."), HttpStatusCode.TooManyRequests)
            return@get
        }
        val returnTo = auth.finishSignIn(call, call.request.queryParameters["state"].orEmpty())
        val code = call.request.queryParameters["code"]
        if (returnTo == null || code == null) {
            call.respondPage(
                failed("GitHub sign-in was cancelled, or it was started in another browser."),
                HttpStatusCode.BadRequest
            )
            return@get
        }
        val profile = try {
            identity.identify(code)
        } catch (e: AuthenticationException) {
            logger.warn("GitHub sign-in failed: {}", e.message)
            call.respondPage(failed("GitHub did not confirm your sign-in."), HttpStatusCode.BadGateway)
            return@get
        }
        auth.signedIn(call, accounts.signIn(profile))
        call.respondRedirect(returnTo)
    }

    post("/sign-out") {
        call.handlingAccountErrors {
            auth.form(call)
            auth.signOut(call)
            call.seeOther("/sign-in")
        }
    }

    post("/sign-out-everywhere") {
        call.handlingAccountErrors {
            val (signedIn, _) = auth.form(call)
            credentials.signOutEverywhere(signedIn.user.id)
            call.application.attributes.getOrNull(SignedOutEverywhereKey)?.let { agentSessions ->
                // These pages carry no request context, and without one no task of theirs is in sight.
                val teams = accounts.teamsOf(signedIn.user.id).map { it.team.id }.toSet()
                val person = Principal(signedIn.user.id, signedIn.user.displayName, teams, isLocalOwner = false)
                withContext(RequestContext(person)) { agentSessions.endSessions(person.userId) }
            }
            auth.signOut(call)
            call.seeOther("/sign-in")
        }
    }
}
