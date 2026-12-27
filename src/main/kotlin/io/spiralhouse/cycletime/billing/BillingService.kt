package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.MembershipsTable
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.SeatListener
import io.spiralhouse.cycletime.accounts.TeamsTable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/** Whether a team may still change its data, and why. Reading and exporting are always allowed. */
data class TeamAccess(val writable: Boolean, val reason: String)

data class BillingOverview(
    val access: TeamAccess,
    val status: String?,
    val members: Int,
    val billedSeats: Int,
    val trialEndsAt: Instant,
    val currentPeriodEnd: Instant?,
    val cancelAtPeriodEnd: Boolean,
    val hasCustomer: Boolean,
    val paymentConfigured: Boolean,
    val testMode: Boolean
) {
    /** True when Stripe holds a subscription that would bill, so a second one must not be started. */
    val subscribed: Boolean get() = status in BillingService.EXISTING_STATUSES
}

/**
 * Trials, subscriptions and seats. Stripe is the source of truth for a subscription: every change is
 * read back from it, never taken from a webhook body or a redirect.
 */
class BillingService(
    private val store: AccountsDb,
    private val stripe: StripeClient?,
    private val testMode: Boolean,
    private val baseUrl: String
) : SeatListener {
    private val logger = LoggerFactory.getLogger(BillingService::class.java)
    private val teamLocks = ConcurrentHashMap<String, Mutex>()

    private fun lock(teamId: String) = teamLocks.getOrPut(teamId) { Mutex() }

    suspend fun access(teamId: String): TeamAccess = store.tx {
        val row = subscriptionRow(teamId)
        accessFor(
            row?.get(SubscriptionsTable.status), row?.get(SubscriptionsTable.pastDueSince), trialEnd(teamId)
        )
    }

    suspend fun overview(actorId: String, teamId: String): BillingOverview = store.tx {
        AccountService.requireRole(actorId, teamId)
        val row = subscriptionRow(teamId)
        val status = row?.get(SubscriptionsTable.status)
        val trialEnd = trialEnd(teamId)
        BillingOverview(
            access = accessFor(status, row?.get(SubscriptionsTable.pastDueSince), trialEnd),
            status = status,
            members = memberCount(teamId),
            billedSeats = row?.get(SubscriptionsTable.quantity) ?: 0,
            trialEndsAt = trialEnd,
            currentPeriodEnd = row?.get(SubscriptionsTable.currentPeriodEnd),
            cancelAtPeriodEnd = row?.get(SubscriptionsTable.cancelAtPeriodEnd) ?: false,
            hasCustomer = row != null,
            paymentConfigured = stripe != null,
            testMode = testMode
        )
    }

    /** The Stripe Checkout page where an owner subscribes. */
    suspend fun checkoutUrl(actorId: String, teamId: String): String {
        val stripe = requireStripe()
        val teamName = store.tx {
            requireOwner(actorId, teamId)
            TeamsTable.selectAll().where { TeamsTable.id eq teamId }.single()[TeamsTable.name]
        }
        return lock(teamId).withLock {
            val customer = store.tx { subscriptionRow(teamId)?.get(SubscriptionsTable.customerId) }
                ?: stripe.createCustomer(teamId, teamName).also { id -> saveCustomer(teamId, id) }
            apply(teamId, stripe.subscriptions(customer))
            val (seats, trialEnd, status) = store.tx {
                Triple(memberCount(teamId), trialEnd(teamId), subscriptionRow(teamId)?.get(SubscriptionsTable.status))
            }
            if (status in EXISTING_STATUSES) {
                throw AccountException.conflict("This team already has a subscription. Use Manage billing")
            }
            // Checkout only accepts a trial end at least 48 hours away.
            val carriedTrial = trialEnd.takeIf { it > store.time.now() + MIN_CHECKOUT_TRIAL }
            val page = "$baseUrl/teams/$teamId/billing"
            val url = stripe.createCheckoutUrl(
                customer, teamId, seats, carriedTrial, "$page?checkout=done", "$page?checkout=cancelled"
            )
            store.tx { store.audit(teamId, actorId, "billing.checkout_started", "$seats seats") }
            url
        }
    }

    suspend fun portalUrl(actorId: String, teamId: String): String {
        val stripe = requireStripe()
        val customer = store.tx {
            requireOwner(actorId, teamId)
            subscriptionRow(teamId)?.get(SubscriptionsTable.customerId)
        } ?: throw AccountException.conflict("This team has not subscribed yet")
        return stripe.createPortalUrl(customer, "$baseUrl/teams/$teamId/billing")
    }

    /** Re-reads the team's subscription from Stripe and brings the seat count in line. */
    suspend fun refresh(teamId: String) {
        val stripe = stripe ?: return
        lock(teamId).withLock {
            val customer = store.tx { subscriptionRow(teamId)?.get(SubscriptionsTable.customerId) } ?: return
            apply(teamId, stripe.subscriptions(customer))
            updateSeats(stripe, teamId)
        }
    }

    /**
     * Membership changed. A failure here must not undo the membership change, so it is logged; the
     * difference is corrected by the next [refresh], which every webhook and billing page visit runs.
     */
    override suspend fun seatsChanged(teamId: String) {
        val stripe = stripe ?: return
        try {
            lock(teamId).withLock { updateSeats(stripe, teamId) }
        } catch (e: StripeException) {
            logger.warn("Seat count of team {} not yet updated at Stripe: {}", teamId, e.message)
        }
    }

    private suspend fun updateSeats(stripe: StripeClient, teamId: String) {
        val (row, members) = store.tx { subscriptionRow(teamId) to memberCount(teamId) }
        val itemId = row?.get(SubscriptionsTable.itemId) ?: return
        val billable = row[SubscriptionsTable.status] in SEAT_STATUSES
        if (!billable || members < 1 || row[SubscriptionsTable.quantity] == members) return
        stripe.setSeats(itemId, members)
        store.tx {
            SubscriptionsTable.update({ SubscriptionsTable.teamId eq teamId }) {
                it[quantity] = members
                it[updatedAt] = store.time.now()
            }
            store.audit(teamId, null, "billing.seats", "$members seats")
        }
    }

    private suspend fun saveCustomer(teamId: String, customerId: String) = store.tx {
        SubscriptionsTable.insert {
            it[SubscriptionsTable.teamId] = teamId
            it[SubscriptionsTable.customerId] = customerId
            it[updatedAt] = store.time.now()
        }
    }

    private suspend fun apply(teamId: String, subscriptions: List<StripeSubscription>) {
        // Several can exist (an old cancelled one and a new one): the one that bills wins, then the newest.
        val current = subscriptions.maxWithOrNull(
            compareBy<StripeSubscription> { rank(it.status) }.thenBy { it.created }
        ) ?: return
        if (subscriptions.count { it.status in EXISTING_STATUSES } > 1) {
            logger.warn("Team {} has more than one live Stripe subscription; cancel the extra one", teamId)
        }
        store.tx {
            val before = subscriptionRow(teamId) ?: return@tx
            val pastDue = if (current.status == "past_due") {
                before[SubscriptionsTable.pastDueSince] ?: store.time.now()
            } else {
                null
            }
            SubscriptionsTable.update({ SubscriptionsTable.teamId eq teamId }) {
                it[subscriptionId] = current.id
                it[itemId] = current.itemId
                it[status] = current.status
                it[quantity] = current.quantity
                it[currentPeriodEnd] = current.currentPeriodEnd
                it[cancelAtPeriodEnd] = current.cancelAtPeriodEnd
                it[pastDueSince] = pastDue
                it[updatedAt] = store.time.now()
            }
            if (before[SubscriptionsTable.status] != current.status) {
                store.audit(teamId, null, "billing.status", current.status)
            }
        }
    }

    private fun accessFor(status: String?, pastDueSince: Instant?, trialEnd: Instant): TeamAccess {
        val now = store.time.now()
        return when {
            status == "active" || status == "trialing" -> TeamAccess(true, "Subscribed")
            status == "past_due" && pastDueSince != null && now < pastDueSince + PAYMENT_GRACE ->
                TeamAccess(true, "Payment is overdue. Update the card to keep making changes")
            now < trialEnd -> TeamAccess(true, "Free trial")
            status == "past_due" || status == "unpaid" ->
                TeamAccess(false, "Read-only: payment is overdue. Everything can still be read and exported")
            else -> TeamAccess(
                false, "Read-only: the trial or subscription has ended. Everything can still be read and exported"
            )
        }
    }

    private fun requireStripe(): StripeClient =
        stripe ?: throw AccountException.conflict("Payment is not set up on this server")

    private fun requireOwner(actorId: String, teamId: String) {
        if (AccountService.requireRole(actorId, teamId) != Role.OWNER) {
            throw AccountException.forbidden("Only a team owner can manage billing")
        }
    }

    private fun subscriptionRow(teamId: String) =
        SubscriptionsTable.selectAll().where { SubscriptionsTable.teamId eq teamId }.singleOrNull()

    private fun trialEnd(teamId: String): Instant {
        val team = TeamsTable.selectAll().where { TeamsTable.id eq teamId }.singleOrNull()
            ?: throw AccountException.notFound("Team")
        return team[TeamsTable.createdAt] + TRIAL
    }

    private fun memberCount(teamId: String): Int =
        MembershipsTable.selectAll().where { MembershipsTable.teamId eq teamId }.count().toInt()

    private fun rank(status: String) = when (status) {
        "active", "trialing" -> 4
        "past_due" -> 3
        "unpaid", "paused" -> 2
        "incomplete" -> 1
        else -> 0
    }

    companion object {
        val TRIAL = 14.days
        val PAYMENT_GRACE = 7.days
        private val MIN_CHECKOUT_TRIAL = 49.hours
        val EXISTING_STATUSES = setOf("active", "trialing", "past_due", "unpaid", "paused")
        private val SEAT_STATUSES = setOf("active", "trialing", "past_due")
    }
}
