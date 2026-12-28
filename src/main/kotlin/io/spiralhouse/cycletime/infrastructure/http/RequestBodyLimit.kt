package io.spiralhouse.cycletime.infrastructure.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.spiralhouse.cycletime.infrastructure.auth.Security
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import org.slf4j.LoggerFactory
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How much request body the server takes, and how much of it all requests together may hold. */
data class BodyLimits(
    /** Sign-in, OAuth and account forms. */
    val form: Int = 16 * KB,
    val standard: Int = MB,
    val mcp: Int = 4 * MB,
    /** Bodies above [form] held at once, for requests without a sign-in and with one. */
    val anonymousBudget: Long = 16L * MB,
    val signedInBudget: Long = 64L * MB,
    /** Webhooks have their own, so that uploads elsewhere cannot hold up Stripe or a tracker. */
    val webhookBudget: Long = 8L * MB,
    /** Webhook bodies above [form] that one address may have open; a further one displaces the oldest. */
    val webhookPerAddress: Int = 4,
    /** A service that calls a webhook sends its body at once. */
    val webhookReadTimeout: Duration = 5.seconds,
    /**
     * Bodies above [form] that one address may have open without a sign-in. Smaller ones are never
     * counted: behind a proxy everyone can share one address.
     */
    val anonymousPerAddress: Int = 8,
    val readTimeout: Duration = 30.seconds,
    /** Shorter without a sign-in, so that slow uploads cannot keep a share of the budget for long. */
    val anonymousReadTimeout: Duration = 10.seconds
) {
    /** By path, read the way routing reads it: empty segments dropped, the rest decoded. */
    fun forPath(path: String): Int {
        return when (firstSegment(path)) {
            "oauth", "sign-in", "sign-out", "sign-out-everywhere", "teams", "account", "invite", "login" -> form
            "mcp" -> mcp
            else -> standard
        }
    }

    private fun firstSegment(path: String): String? = path.split('/').firstOrNull { it.isNotEmpty() }
        ?.let { runCatching { it.decodeURLPart() }.getOrDefault(it) }

    private companion object {
        const val KB = 1024
        const val MB = 1024 * KB
    }
}

private val BodyKey = AttributeKey<ByteArray>("cycletime.request-body")
private const val CHUNK = 8 * 1024
/** Ktor writes its answer the moment after it fails our read; this is far more than it needs. */
private val KTOR_ANSWERS = 200.milliseconds
private val logger = LoggerFactory.getLogger("RequestBodyLimit")

private class Budget(private val max: Long) {
    private val used = AtomicLong()

    fun take(bytes: Int): Boolean {
        if (used.addAndGet(bytes.toLong()) <= max) return true
        used.addAndGet(-bytes.toLong())
        return false
    }

    fun held(): Long = used.get()

    fun give(bytes: Long) {
        used.addAndGet(-bytes)
    }
}

private class Refusal(val status: HttpStatusCode, val message: String)

/**
 * Reads every request body, counting as it goes, before any handler sees it: nothing behind this can
 * be made to hold more than its limit, whatever the request says about its length. Install it after
 * the sign-in gate, so that a request the gate refuses is never read.
 *
 * @return how many bytes of the anonymous budget are taken right now
 */
fun Application.installRequestBodyLimit(security: Security, limits: BodyLimits = BodyLimits()): () -> Long {
    val anonymous = Budget(limits.anonymousBudget)
    val signedIn = Budget(limits.signedInBudget)
    val webhooks = WebhookUploads(limits.webhookBudget, limits.webhookPerAddress)
    val open = ConcurrentHashMap<String, Int>()

    receivePipeline.intercept(ApplicationReceivePipeline.Before) {
        call.attributes.getOrNull(BodyKey)?.let { proceedWith(ByteReadChannel(it)) }
    }

    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()
        val limit = limits.forPath(path)
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        val public = security.isPublic(path)
        val webhook = security.webhook(path)
        val budget = if (public) anonymous else signedIn
        val tooLarge = Refusal(HttpStatusCode.PayloadTooLarge, "Request body is larger than $limit bytes")
        var address: String? = null
        var held = 0L
        var upload: WebhookUploads.Upload? = null
        val busy = Refusal(HttpStatusCode.ServiceUnavailable, "Server busy")

        /** Whether [count] more bytes, making [total], may be kept; the reason if not. */
        fun refusalFor(total: Int, count: Int, reading: Job): Refusal? {
            if (total > limit) return tooLarge
            // What every form fits in is free, so that large uploads cannot shut sign-in out.
            val counted = (total - limits.form).coerceIn(0, count)
            if (counted == 0) return null
            if (webhook != null) {
                val own = upload ?: webhooks.begin(security.clientAddress(call), reading).also { upload = it }
                return busy.takeUnless { webhooks.take(own, counted) }
            }
            if (public && address == null) {
                address = security.clientAddress(call)
                if (open.merge(address!!, 1, Int::plus)!! > limits.anonymousPerAddress) {
                    return Refusal(HttpStatusCode.TooManyRequests, "Too many large requests at once")
                }
            }
            if (!budget.take(counted)) return busy
            held += counted
            return null
        }

        // A request with no length, or a length of zero, and no transfer coding has no body. Its channel
        // must not be read: for a request that asks to upgrade, it is the connection and does not end.
        // Java's client sends such upgrades with Content-Length: 0.
        if ((declared ?: 0L) == 0L && call.request.header(HttpHeaders.TransferEncoding) == null) {
            call.attributes.put(BodyKey, ByteArray(0))
            return@intercept
        }

        val timeout = when {
            webhook != null -> limits.webhookReadTimeout
            public -> limits.anonymousReadTimeout
            else -> limits.readTimeout
        }

        try {
            val unreadable = when {
                declared != null && declared > limit -> tooLarge
                webhook != null && !webhook.looksSigned(call) ->
                    Refusal(HttpStatusCode.BadRequest, "Signature missing or malformed")
                else -> null
            }
            if (unreadable != null) {
                call.refuseBody(unreadable)
                return@intercept finish()
            }
            val body = ByteArrayOutputStream()
            var refusal: Refusal? = null
            var cutOff = true // until the body has been read to its end
            var unframed = false
            val finished = withTimeoutOrNull(timeout) {
                // A job of its own, so that a webhook upload can be displaced while it waits for bytes.
                launch {
                    val reading = currentCoroutineContext().job
                    try {
                        val source = call.request.receiveChannel()
                        val chunk = ByteArray(CHUNK)
                        while (refusal == null) {
                            val count = source.readAvailable(chunk)
                            if (count < 0) break
                            refusal = refusalFor(body.size() + count, count, reading)
                            if (refusal == null) body.write(chunk, 0, count)
                        }
                        // Ktor does not report a chunked body that breaks off exactly between two chunks.
                        cutOff = source.closedCause != null || (declared != null && body.size() < declared)
                        unframed = declared == null && source.closedCause != null
                        if (!cutOff && refusal == null) upload?.let(webhooks::arrived)
                    } catch (e: IOException) {
                        logger.debug("The request body broke off: {}", e.javaClass.simpleName)
                        unframed = declared == null
                    }
                }.join()
            }
            if (upload?.displaced == true && cutOff) refusal = busy
            if (unframed) {
                // Ktor answers broken chunked framing with a 400 of its own, on the same response. Leave
                // it the response: two writers can end in a 500, or in no answer at all.
                delay(KTOR_ANSWERS)
                return@intercept finish()
            }
            val failed = refusal ?: Refusal(HttpStatusCode.RequestTimeout, "Request body took too long")
                .takeIf { finished == null }
                // Half a request must not be carried out as if it were a whole one.
                ?: Refusal(HttpStatusCode.BadRequest, "Request body ended too early").takeIf { cutOff }
            if (failed != null) {
                call.refuseBody(failed)
                return@intercept finish()
            }
            call.attributes.put(BodyKey, body.toByteArray())
            proceed()
        } finally {
            upload?.let(webhooks::end)
            budget.give(held)
            address?.let { key -> open.compute(key) { _, count -> count?.minus(1)?.takeIf { it > 0 } } }
        }
    }
    return anonymous::held
}

private suspend fun ApplicationCall.refuseBody(refusal: Refusal) = answerUnlessGone {
    // The rest of the body is not wanted, so the connection cannot be used again.
    response.header(HttpHeaders.Connection, "close")
    respondText("""{"error":"${refusal.message}"}""", ContentType.Application.Json, refusal.status)
}
