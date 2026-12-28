package io.spiralhouse.cycletime.billing

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.infrastructure.http.webhook
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.TeamMembership
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.web.SignedIn
import io.spiralhouse.cycletime.accounts.web.WebAuth
import io.spiralhouse.cycletime.accounts.web.actionForm
import io.spiralhouse.cycletime.accounts.web.handlingAccountErrors
import io.spiralhouse.cycletime.accounts.web.notice
import io.spiralhouse.cycletime.accounts.web.page
import io.spiralhouse.cycletime.accounts.web.respondPage
import io.spiralhouse.cycletime.accounts.serve
import io.spiralhouse.cycletime.accounts.WorkGate
import io.spiralhouse.cycletime.accounts.web.seeOther
import io.spiralhouse.cycletime.accounts.web.teamNav
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.h2
import kotlinx.html.p
import org.slf4j.LoggerFactory

private const val MAX_WEBHOOK_BYTES = 262_144L

/** Where the billing forms may send the browser after a redirect. */
private const val STRIPE_PAGES = "https://checkout.stripe.com https://billing.stripe.com"

private val logger = LoggerFactory.getLogger("Billing")

/** Not behind the sign-in gate, so it takes its own place among the requests worked on. */
private suspend fun ApplicationCall.sendExport(
    export: TeamExport,
    gate: WorkGate,
    userId: String,
    teamId: String
) {
    var file: Path? = null
    try {
        gate.serve(this, userId) {
            val written = try {
                export.newFile().also {
                    file = it
                    export.write(userId, teamId, it)
                }
            } catch (e: IOException) {
                logger.error("An export could not be written: {}", e.message)
                respondText(
                    "The export could not be written; the server's disk may be full. Nothing was changed.",
                    status = HttpStatusCode.InsufficientStorage
                )
                return@serve
            }
            response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"cycletime-export.json\"")
            response.header(HttpHeaders.CacheControl, "no-store")
            // The place is free again by now; the download itself has its own limit.
            withTimeoutOrNull(export.timeLimit) {
                respond(LocalFileContent(written.toFile(), ContentType.Application.Json))
            } ?: logger.info("Gave up on an export download that took longer than {}", export.timeLimit)
        }
    } finally {
        file?.let(Files::deleteIfExists)
    }
}

fun Route.billingRoutes(
    billing: BillingService,
    webhook: StripeWebhook?,
    export: TeamExport,
    accounts: AccountService,
    auth: WebAuth,
    gate: WorkGate
) {
    get("/teams/{teamId}/export") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors {
            val teamId = call.parameters["teamId"].orEmpty()
            accounts.membership(signedIn.user.id, teamId) // a stranger learns nothing about downloads
            val started = export.alone(teamId) { call.sendExport(export, gate, signedIn.user.id, teamId) }
            if (!started) {
                call.respondText(
                    "This team's export is already being downloaded. Try again when that has finished.",
                    status = HttpStatusCode.TooManyRequests
                )
            }
        }
    }

    get("/teams/{teamId}/billing") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors {
            val teamId = call.parameters["teamId"].orEmpty()
            val membership = accounts.membership(signedIn.user.id, teamId)
            val stale = try {
                billing.refresh(teamId)
                false
            } catch (e: StripeException) {
                logger.warn("Billing page shows stored state: {}", e.message)
                true
            }
            val overview = billing.overview(signedIn.user.id, teamId)
            val returned = call.request.queryParameters["checkout"]
            call.respondPage(
                billingPage(signedIn, membership, overview, returned, stale),
                formRedirect = STRIPE_PAGES
            )
        }
    }

    post("/teams/{teamId}/billing/checkout") {
        call.toStripe(auth) { signedIn, teamId -> billing.checkoutUrl(signedIn.user.id, teamId) }
    }

    post("/teams/{teamId}/billing/portal") {
        call.toStripe(auth) { signedIn, teamId -> billing.portalUrl(signedIn.user.id, teamId) }
    }

    webhook("/billing/webhook", { StripeSignature.wellFormed(it.request.headers["Stripe-Signature"]) }) {
        val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (webhook == null) {
            call.respond(HttpStatusCode.NotFound, "")
            return@webhook
        }
        if (length == null || length > MAX_WEBHOOK_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge, "")
            return@webhook
        }
        val status = try {
            when (webhook.handle(call.receiveText(), call.request.headers["Stripe-Signature"])) {
                StripeWebhook.Outcome.BAD_SIGNATURE, StripeWebhook.Outcome.BAD_REQUEST -> HttpStatusCode.BadRequest
                else -> HttpStatusCode.OK
            }
        } catch (e: StripeException) {
            logger.warn("Webhook not processed, Stripe will retry: {}", e.message)
            HttpStatusCode.ServiceUnavailable
        }
        call.respond(status, "")
    }
}

private suspend fun ApplicationCall.toStripe(auth: WebAuth, url: suspend (SignedIn, String) -> String) {
    handlingAccountErrors {
        val (signedIn, _) = auth.form(this)
        val target = try {
            url(signedIn, parameters["teamId"].orEmpty())
        } catch (e: StripeException) {
            logger.warn("Stripe request failed: {}", e.message)
            throw AccountException.conflict("${e.message}. Nothing was charged; try again later")
        }
        seeOther(target)
    }
}

private fun billingPage(
    signedIn: SignedIn,
    membership: TeamMembership,
    overview: BillingOverview,
    returned: String?,
    stale: Boolean
): String = page("Billing: ${membership.team.name}", signedIn.user.login) {
    teamNav(membership.team.id)
    notice(overview.access.reason, warn = !overview.access.writable)
    if (stale) notice("Stripe could not be reached; this is the last state we read from it.", warn = true)
    if (returned == "done" && !overview.subscribed) {
        notice("Stripe has not confirmed a subscription yet. Reload this page in a moment.")
    }
    if (returned == "cancelled") notice("Checkout was cancelled. Nothing was charged.")
    subscriptionFacts(overview)
    h2 { +"Payment" }
    val team = "/teams/${membership.team.id}/billing"
    when {
        !overview.paymentConfigured -> p {
            +"Payment is not set up on this server, so this team cannot subscribe. Ask whoever runs the server."
        }
        membership.role != Role.OWNER -> p { +"Only a team owner can manage billing." }
        else -> {
            if (overview.testMode) {
                notice("Stripe test mode: no real money moves. Use card 4242 4242 4242 4242.")
            }
            if (!overview.subscribed) {
                p { +"\$16 per member per month. Members added or removed later are prorated." }
                p { actionForm("$team/checkout", signedIn.csrf, "Subscribe with Stripe", "") }
            }
            if (overview.hasCustomer) {
                p { actionForm("$team/portal", signedIn.csrf, "Manage billing") }
            }
        }
    }
    h2 { +"Your data" }
    p { +"It is never deleted or hidden for non-payment." }
    p { a(href = "/teams/${membership.team.id}/export") { +"Download everything as JSON" } }
}

private fun FlowContent.subscriptionFacts(overview: BillingOverview) {
    p { +"Members: ${overview.members}" }
    if (overview.subscribed) {
        p { +"Subscription: ${overview.status?.replace('_', ' ')}, ${overview.billedSeats} seats" }
        if (overview.billedSeats != overview.members) {
            p { +"The seat count at Stripe has not caught up with the member count yet." }
        }
        overview.currentPeriodEnd?.let {
            val word = if (overview.cancelAtPeriodEnd) "Ends" else "Renews"
            p { +"$word on ${it.toString().take(10)}" }
        }
    } else {
        p { +"Trial ends on ${overview.trialEndsAt.toString().take(10)}" }
    }
}
