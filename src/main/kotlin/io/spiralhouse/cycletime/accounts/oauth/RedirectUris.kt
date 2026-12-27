package io.spiralhouse.cycletime.accounts.oauth

import java.net.URI
import java.net.URISyntaxException

/**
 * Which redirect addresses a client may register, and how a presented one is compared: character for
 * character, except that a loopback address may use any port (native apps pick one at run time).
 */
object RedirectUris {
    private val loopbackHosts = setOf("localhost", "127.0.0.1", "[::1]")
    private const val MAX_LENGTH = 500

    private fun parse(value: String): URI? = try {
        URI(value).takeIf {
            value.length <= MAX_LENGTH && it.host != null && it.rawFragment == null && it.rawUserInfo == null
        }
    } catch (e: URISyntaxException) {
        null
    }

    private fun URI.isLoopback() = scheme.equals("http", ignoreCase = true) && host.lowercase() in loopbackHosts

    fun isAllowed(value: String): Boolean {
        val uri = parse(value) ?: return false
        return uri.scheme.equals("https", ignoreCase = true) || uri.isLoopback()
    }

    fun isLoopback(value: String): Boolean = parse(value)?.isLoopback() == true

    fun matches(registered: String, presented: String): Boolean {
        if (!isAllowed(presented)) return false
        if (registered == presented) return true
        val a = parse(registered) ?: return false
        val b = parse(presented)!!
        return a.isLoopback() && b.isLoopback() && a.host == b.host &&
            a.rawPath == b.rawPath && a.rawQuery == b.rawQuery
    }
}
