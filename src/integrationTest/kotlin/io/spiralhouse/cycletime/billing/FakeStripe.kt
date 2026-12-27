package io.spiralhouse.cycletime.billing

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The part of Stripe that CycleTime uses, with state: prices, customers, Checkout Sessions and
 * subscriptions, and webhook events signed the way Stripe signs them.
 */
class FakeStripe : AutoCloseable {
    class Subscription(
        val id: String,
        val customer: String,
        var quantity: Int,
        var status: String,
        val created: Long,
        var periodEnd: Long,
        var cancelAtPeriodEnd: Boolean = false
    )

    class Session(val id: String, val form: Parameters)

    class Price(val id: String, val form: Parameters)

    val prices = mutableListOf<Price>()
    val customers = mutableMapOf<String, Parameters>()
    val sessions = mutableListOf<Session>()
    val subscriptions = mutableListOf<Subscription>()
    val seatUpdates = mutableListOf<Parameters>()
    val apiVersions = mutableSetOf<String?>()
    private val idempotent = mutableMapOf<String, String>()
    private var sequence = 0

    /** When true every call answers 500, as in an outage. */
    @Volatile var down = false

    private fun next(prefix: String) = "${prefix}_${++sequence}"

    private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        routing {
            get("/v1/prices") {
                api(call) {
                    val key = call.request.queryParameters["lookup_keys[]"]
                    list(prices.filter { it.form["lookup_key"] == key }.map { price(it) })
                }
            }
            post("/v1/prices") {
                val form = call.receiveParameters()
                api(call) { price(Price(next("price"), form).also(prices::add)) }
            }
            post("/v1/customers") {
                val form = call.receiveParameters()
                api(call) {
                    val id = next("cus")
                    customers[id] = form
                    buildJsonObject { put("id", id) }
                }
            }
            post("/v1/checkout/sessions") {
                val form = call.receiveParameters()
                api(call) {
                    val session = Session(next("cs_test"), form).also(sessions::add)
                    buildJsonObject {
                        put("id", session.id)
                        put("url", "https://checkout.stripe.com/c/pay/${session.id}")
                    }
                }
            }
            post("/v1/billing_portal/sessions") {
                val form = call.receiveParameters()
                api(call) {
                    buildJsonObject { put("url", "https://billing.stripe.com/p/session/${form["customer"]}") }
                }
            }
            get("/v1/subscriptions") {
                api(call) {
                    val customer = call.request.queryParameters["customer"]
                    list(subscriptions.filter { it.customer == customer }.map { subscription(it) })
                }
            }
            post("/v1/subscription_items/{item}") {
                val form = call.receiveParameters()
                val item = call.parameters["item"]!!
                api(call) {
                    val found = subscriptions.single { "si_${it.id}" == item }
                    found.quantity = form["quantity"]!!.toInt()
                    seatUpdates += form
                    buildJsonObject { put("id", item) }
                }
            }
        }
    }.start()

    val url: String = runBlocking { "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}" }

    private suspend fun api(call: ApplicationCall, answer: () -> JsonObject) {
        apiVersions += call.request.headers["Stripe-Version"]
        val authorized = call.request.headers[HttpHeaders.Authorization] == "Bearer sk_test_fake"
        if (!authorized || down) {
            val status = if (down) HttpStatusCode.InternalServerError else HttpStatusCode.Unauthorized
            call.respondText("""{"error":{"message":"fake Stripe refused"}}""", ContentType.Application.Json, status)
            return
        }
        val key = call.request.headers["Idempotency-Key"]?.let { "${call.request.local.uri} $it" }
        val body = synchronized(this) {
            key?.let { idempotent[it] } ?: answer().toString().also { if (key != null) idempotent[key] = it }
        }
        call.respondText(body, ContentType.Application.Json)
    }

    private fun list(items: List<JsonObject>) = buildJsonObject {
        putJsonArray("data") { items.forEach { add(it) } }
        put("has_more", false)
    }

    private fun price(price: Price) = buildJsonObject {
        put("id", price.id)
        put("unit_amount", price.form["unit_amount"]!!.toLong())
        put("currency", price.form["currency"]!!)
        putJsonObject("recurring") { put("interval", price.form["recurring[interval]"]!!) }
    }

    private fun subscription(s: Subscription) = buildJsonObject {
        put("id", s.id)
        put("customer", s.customer)
        put("status", s.status)
        put("created", s.created)
        put("cancel_at_period_end", s.cancelAtPeriodEnd)
        putJsonObject("items") {
            putJsonArray("data") {
                addJsonObject {
                    put("id", "si_${s.id}")
                    put("quantity", s.quantity)
                    put("current_period_end", s.periodEnd)
                }
            }
        }
    }

    /** What happens when the customer pays on the Checkout page. */
    fun completeCheckout(session: Session, now: Long): Subscription = synchronized(this) {
        val trialEnd = session.form["subscription_data[trial_end]"]?.toLong()
        Subscription(
            id = next("sub"),
            customer = session.form["customer"]!!,
            quantity = session.form["line_items[0][quantity]"]!!.toInt(),
            status = if (trialEnd != null) "trialing" else "active",
            created = now,
            periodEnd = trialEnd ?: (now + MONTH_SECONDS)
        ).also(subscriptions::add)
    }

    /** An event body in Stripe's shape, about [objectFields]. */
    fun event(id: String, type: String, objectFields: JsonObjectBuilder.() -> Unit): String = buildJsonObject {
        put("id", id)
        put("type", type)
        put("livemode", false)
        putJsonObject("data") { putJsonObject("object", objectFields) }
    }.toString()

    fun signature(payload: String, timestamp: Long, secret: String = WEBHOOK_SECRET): String =
        StripeSignature.sign(secret, timestamp, payload)

    override fun close() {
        server.stop(0, 0)
    }

    companion object {
        const val WEBHOOK_SECRET = "whsec_fake"
        private const val MONTH_SECONDS = 30L * 24 * 3600
    }
}
