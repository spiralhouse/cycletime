package io.spiralhouse.cycletime.accounts.oauth

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class ClientDocument(val name: String, val redirectUris: List<String>, val cacheFor: Duration)

/** Reads the metadata document a client publishes at its client id URL. */
fun interface ClientMetadataFetcher {
    /** The document at [url], or null when it cannot be fetched or is not valid. */
    suspend fun fetch(url: String): ClientDocument?
}

object ClientDocuments {
    const val MAX_BYTES = 5 * 1024

    /** A client id that is a URL must be https with a path and nothing that can disguise it. */
    fun isDocumentUrl(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        val path = uri.rawPath.orEmpty()
        return value.length <= 500 && uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null &&
            uri.rawFragment == null && path.length > 1 &&
            path.split('/').none { it == "." || it == ".." }
    }

    fun parse(url: String, body: String, cacheFor: Duration): ClientDocument? {
        val json = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        fun text(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val uris = (json["redirect_uris"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .orEmpty()
        val name = text("client_name")?.trim().orEmpty()
        val valid = text("client_id") == url && name.isNotEmpty() && uris.isNotEmpty() && uris.size <= 10
        return if (valid) ClientDocument(name.take(200), uris.filter(RedirectUris::isAllowed), cacheFor) else null
    }

    /** True for addresses on the public internet; anything local or reserved is refused. */
    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address.map { it.toInt() and 0xff }
        return when (address) {
            // 0.0.0.0/8, carrier-grade NAT 100.64.0.0/10, benchmarking 198.18.0.0/15, reserved 240.0.0.0/4
            is Inet4Address -> !(bytes[0] == 0 || (bytes[0] == 100 && bytes[1] in 64..127) ||
                (bytes[0] == 198 && bytes[1] in 18..19) || bytes[0] >= 240)
            // Global unicast is 2000::/3; everything else (unique local, NAT64, mapped) is refused.
            is Inet6Address -> bytes[0] and 0xe0 == 0x20
            else -> false
        }
    }
}

/**
 * Fetches documents over https only, without following redirects, from public addresses, with a size
 * and time limit. A certificate for the requested host is required, which also defeats DNS rebinding.
 *
 * @param allowedHosts when not empty, the only hosts documents are fetched from
 */
class HttpClientMetadataFetcher(
    private val client: HttpClient = HttpClient(io.ktor.client.engine.cio.CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 5.seconds.inWholeMilliseconds }
    },
    private val allowedHosts: Set<String> = emptySet()
) : ClientMetadataFetcher {
    private val logger = LoggerFactory.getLogger(HttpClientMetadataFetcher::class.java)

    override suspend fun fetch(url: String): ClientDocument? {
        if (!ClientDocuments.isDocumentUrl(url)) return null
        val host = URI(url).host.lowercase()
        if (allowedHosts.isNotEmpty() && host !in allowedHosts) return null
        return runCatching {
            val addresses = withContext(Dispatchers.IO) { InetAddress.getAllByName(host) }
            if (!addresses.all(ClientDocuments::isPublicAddress)) return null
            client.prepareGet(url).execute { response ->
                if (response.status != HttpStatusCode.OK) return@execute null
                val bytes = response.bodyAsChannel().readRemaining(ClientDocuments.MAX_BYTES + 1L).readByteArray()
                if (bytes.size > ClientDocuments.MAX_BYTES) return@execute null
                ClientDocuments.parse(url, bytes.decodeToString(), cacheLifetime(response.headers[HttpHeaders.CacheControl]))
            }
        }.onFailure { logger.warn("Could not fetch client metadata from {}: {}", host, it.message) }.getOrNull()
    }

    private fun cacheLifetime(header: String?): Duration {
        val maxAge = header?.let { Regex("max-age=(\\d{1,9})").find(it) }?.groupValues?.get(1)?.toLong()
        return (maxAge?.seconds ?: 1.hours).coerceIn(5.minutes, 24.hours)
    }
}
