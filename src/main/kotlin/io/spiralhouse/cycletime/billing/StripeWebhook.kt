package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.Secrets
import io.spiralhouse.cycletime.domain.services.TimeProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update
import kotlin.math.abs

/** The `Stripe-Signature` check: HMAC-SHA256 of "timestamp.body", within five minutes. */
object StripeSignature {
    private const val TOLERANCE_SECONDS = 300L

    fun sign(secret: String, timestamp: Long, payload: String): String =
        "t=$timestamp,v1=${Secrets.hmacHex(secret, "$timestamp.$payload")}"

    fun verify(secret: String, header: String?, payload: String, time: TimeProvider): Boolean {
        val parts = header?.split(',')?.map { it.trim().split('=', limit = 2) }?.filter { it.size == 2 }
            ?: return false
        val timestamp = parts.firstOrNull { it[0] == "t" }?.get(1)?.toLongOrNull() ?: return false
        if (abs(time.now().epochSeconds - timestamp) > TOLERANCE_SECONDS) return false
        val expected = Secrets.hmacHex(secret, "$timestamp.$payload")
        return parts.any { it[0] == "v1" && Secrets.constantTimeEquals(it[1], expected) }
    }
}

/**
 * Handles Stripe's event notifications. An event only tells us which team to look at again: its state
 * is then read from Stripe, so late or reordered events cannot roll anything back.
 */
class StripeWebhook(
    private val store: AccountsDb,
    private val billing: BillingService,
    private val settings: StripeSettings
) {
    enum class Outcome { PROCESSED, DUPLICATE, IGNORED, BAD_SIGNATURE, BAD_REQUEST }

    /** Throws [StripeException] when the state could not be read, so that Stripe delivers again. */
    suspend fun handle(payload: String, signature: String?): Outcome {
        if (!StripeSignature.verify(settings.webhookSecret, signature, payload, store.time)) {
            return Outcome.BAD_SIGNATURE
        }
        val event = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
        val id = event?.text("id")
        val type = event?.text("type")
        val subject = (event?.get("data") as? JsonObject)?.get("object") as? JsonObject
        if (id == null || id.length > MAX_ID || type == null || subject == null) return Outcome.BAD_REQUEST
        val liveEvent = (event["livemode"] as? JsonPrimitive)?.booleanOrNull == true
        if (liveEvent && settings.testMode) return Outcome.BAD_REQUEST

        val customer = subject.text("customer")
        val teamId = customer?.takeIf { HANDLED.any { prefix -> type.startsWith(prefix) } }?.let { teamOf(it) }
            ?: return Outcome.IGNORED
        if (alreadyProcessed(id, type)) return Outcome.DUPLICATE
        billing.refresh(teamId)
        store.tx {
            BillingEventsTable.update({ BillingEventsTable.eventId eq id }) { it[processedAt] = store.time.now() }
        }
        return Outcome.PROCESSED
    }

    private suspend fun teamOf(customerId: String): String? = store.tx {
        SubscriptionsTable.selectAll().where { SubscriptionsTable.customerId eq customerId }
            .singleOrNull()?.get(SubscriptionsTable.teamId)
    }

    private suspend fun alreadyProcessed(id: String, eventType: String): Boolean = store.tx {
        val seen = BillingEventsTable.selectAll().where { BillingEventsTable.eventId eq id }.singleOrNull()
        if (seen == null) {
            BillingEventsTable.insert {
                it[eventId] = id
                it[type] = eventType.take(MAX_TYPE)
                it[receivedAt] = store.time.now()
            }
        }
        seen?.get(BillingEventsTable.processedAt) != null
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        const val MAX_ID = 100
        const val MAX_TYPE = 80
        val HANDLED = listOf("checkout.session.", "customer.subscription.", "invoice.")
    }
}
