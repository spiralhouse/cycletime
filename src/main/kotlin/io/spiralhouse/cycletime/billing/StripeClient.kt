package io.spiralhouse.cycletime.billing

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.encodeURLPathPart
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import java.io.IOException

/** Stripe refused a request or could not be reached. The message never contains the key. */
class StripeException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class StripeSubscription(
    val id: String,
    val status: String,
    val itemId: String,
    val quantity: Int,
    val currentPeriodEnd: Instant?,
    val cancelAtPeriodEnd: Boolean,
    val created: Long
)

/** The few calls CycleTime makes, as plain form requests (no SDK, so it builds into the native binary). */
class StripeClient(
    private val secretKey: String,
    private val apiBase: String = "https://api.stripe.com",
    private val client: HttpClient = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = TIMEOUT_MILLIS }
    }
) {
    private val logger = LoggerFactory.getLogger(StripeClient::class.java)

    @Volatile private var cachedPriceId: String? = null

    /** The $16 per seat per month price, found by its lookup key or created the first time. */
    suspend fun seatPriceId(): String {
        cachedPriceId?.let { return it }
        val found = get("/v1/prices", parameters {
            append("lookup_keys[]", LOOKUP_KEY)
            append("active", "true")
        }).list().firstOrNull()
        val price = found ?: post(
            "/v1/prices",
            parameters {
                append("currency", CURRENCY)
                append("unit_amount", SEAT_CENTS.toString())
                append("recurring[interval]", "month")
                append("lookup_key", LOOKUP_KEY)
                append("product_data[name]", "CycleTime Team")
            },
            idempotencyKey = LOOKUP_KEY
        )
        val recurring = price["recurring"] as? JsonObject
        if (price.long("unit_amount") != SEAT_CENTS || price.text("currency") != CURRENCY ||
            recurring?.text("interval") != "month"
        ) {
            throw StripeException("The Stripe price '$LOOKUP_KEY' is not \$16 per month; fix it in Stripe")
        }
        return price.required("id").also { cachedPriceId = it }
    }

    suspend fun createCustomer(teamId: String, teamName: String): String = post(
        "/v1/customers",
        parameters {
            append("name", teamName)
            append("metadata[team_id]", teamId)
        },
        idempotencyKey = "cycletime-customer-$teamId"
    ).required("id")

    /** A hosted Checkout page for a subscription of [seats]; [trialEnd] carries over unused trial days. */
    suspend fun createCheckoutUrl(
        customerId: String,
        teamId: String,
        seats: Int,
        trialEnd: Instant?,
        successUrl: String,
        cancelUrl: String
    ): String {
        val priceId = seatPriceId()
        return post(
            "/v1/checkout/sessions",
            parameters {
                append("mode", "subscription")
                append("customer", customerId)
                append("client_reference_id", teamId)
                append("line_items[0][price]", priceId)
                append("line_items[0][quantity]", seats.toString())
                append("subscription_data[metadata][team_id]", teamId)
                if (trialEnd != null) append("subscription_data[trial_end]", trialEnd.epochSeconds.toString())
                append("success_url", successUrl)
                append("cancel_url", cancelUrl)
            }
        ).required("url")
    }

    suspend fun createPortalUrl(customerId: String, returnUrl: String): String = post(
        "/v1/billing_portal/sessions",
        parameters {
            append("customer", customerId)
            append("return_url", returnUrl)
        }
    ).required("url")

    suspend fun subscriptions(customerId: String): List<StripeSubscription> =
        get("/v1/subscriptions", parameters {
            append("customer", customerId)
            append("status", "all")
            append("limit", "100")
        }).list().map { it.toSubscription() }

    suspend fun setSeats(itemId: String, seats: Int) {
        post(
            "/v1/subscription_items/${itemId.encodeURLPathPart()}",
            parameters {
                append("quantity", seats.toString())
                append("proration_behavior", "create_prorations")
            }
        )
    }

    private suspend fun get(path: String, query: Parameters): JsonObject =
        send(HttpMethod.Get, "$path?${query.formUrlEncode()}", null, null)

    private suspend fun post(path: String, form: Parameters, idempotencyKey: String? = null): JsonObject =
        send(HttpMethod.Post, path, form, idempotencyKey)

    private suspend fun send(
        verb: HttpMethod,
        path: String,
        form: Parameters?,
        idempotencyKey: String?
    ): JsonObject {
        val (ok, status, body) = try {
            val response = client.request(apiBase + path) {
                method = verb
                header(HttpHeaders.Authorization, "Bearer $secretKey")
                header("Stripe-Version", API_VERSION)
                if (idempotencyKey != null) header("Idempotency-Key", idempotencyKey)
                if (form != null) setBody(FormDataContent(form))
            }
            Triple(response.status.isSuccess(), response.status.value, response.bodyAsText())
        } catch (e: IOException) {
            throw StripeException("Stripe could not be reached", e)
        }
        val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
        if (!ok || json == null) {
            val reason = (json?.get("error") as? JsonObject)?.text("message") ?: "no details"
            logger.warn("Stripe refused {} {} with {}: {}", verb.value, path.substringBefore('?'), status, reason)
            throw StripeException("Stripe refused the request: $reason")
        }
        return json
    }

    private fun JsonObject.list(): List<JsonObject> =
        (this["data"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: throw unexpected("data")

    private fun JsonObject.toSubscription(): StripeSubscription {
        val item = (this["items"] as? JsonObject)?.list()?.firstOrNull() ?: throw unexpected("items")
        return StripeSubscription(
            id = required("id"),
            status = required("status"),
            itemId = item.required("id"),
            quantity = item.long("quantity")?.toInt() ?: 0,
            currentPeriodEnd = item.long("current_period_end")?.let { Instant.fromEpochSeconds(it) },
            cancelAtPeriodEnd = (this["cancel_at_period_end"] as? JsonPrimitive)?.booleanOrNull == true ||
                long("cancel_at") != null,
            created = long("created") ?: 0
        )
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.required(key: String) = text(key) ?: throw unexpected(key)
    private fun unexpected(field: String) = StripeException("Stripe's answer had no usable '$field'")

    companion object {
        const val API_VERSION = "2026-12-16.endive"
        const val LOOKUP_KEY = "cycletime_team_seat_monthly"
        const val SEAT_CENTS = 1600L
        const val CURRENCY = "usd"
        private const val TIMEOUT_MILLIS = 15_000L
    }
}
