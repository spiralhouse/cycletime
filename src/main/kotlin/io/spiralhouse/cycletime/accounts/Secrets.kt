package io.spiralhouse.cycletime.accounts

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Random credentials and their hashes. Every credential carries 256 bits of randomness, so a plain
 * SHA-256 is enough to store it: there is nothing to guess and lookups stay a single indexed read.
 */
object Secrets {
    private val random = SecureRandom()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    const val API_TOKEN = "ctp_"
    const val ACCESS_TOKEN = "cta_"
    const val REFRESH_TOKEN = "ctr_"
    const val AUTH_CODE = "ctc_"
    const val INVITATION = "cti_"
    const val WEB_SESSION = "cts_"

    fun generate(prefix: String): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        return prefix + base64.encodeToString(bytes)
    }

    fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    /** Hex digest used as the stored form of a credential. */
    fun hash(value: String): String = sha256(value).joinToString("") { "%02x".format(it) }

    fun base64Url(bytes: ByteArray): String = base64.encodeToString(bytes)

    fun hmacHex(key: String, value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
