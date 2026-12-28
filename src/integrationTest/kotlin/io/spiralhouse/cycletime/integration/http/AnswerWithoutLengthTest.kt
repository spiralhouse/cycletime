package io.spiralhouse.cycletime.integration.http

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.spiralhouse.cycletime.accounts.web.GitHubOAuthIdentity
import io.spiralhouse.cycletime.billing.StripeClient
import io.spiralhouse.cycletime.billing.StripeException
import io.spiralhouse.cycletime.infrastructure.auth.AuthenticationException
import io.spiralhouse.cycletime.infrastructure.config.OAuthConfig
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

private const val PATIENCE = 20_000L
private const val ANSWER = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n{\"data\":[]}"

/** Answers every connection with no length, no chunks and no word of closing, and keeps it open. */
private class Unending : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val open = CopyOnWriteArrayList<Socket>()
    val url = "http://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val socket = server.accept().also { open += it }
                    socket.getInputStream().read(ByteArray(8192))
                    socket.getOutputStream().write(ANSWER.toByteArray())
                    socket.getOutputStream().flush()
                }
            }
        }
    }

    override fun close() {
        server.close()
        open.forEach { it.close() }
    }
}

/**
 * The CIO client reads answers with the same function as the server reads requests, the one that is
 * replaced. An answer whose end cannot be known must still be an ordinary, handled failure, and leave
 * the client able to make the next call.
 */
class AnswerWithoutLengthTest : StringSpec({

    "from Stripe it is a failure to reach Stripe" {
        Unending().use { stripe ->
            val client = StripeClient("sk_test_x", apiBase = stripe.url)
            repeat(2) {
                withTimeout(PATIENCE) { shouldThrow<StripeException> { client.seatPriceId() } }
            }
        }
    }

    "from GitHub it is a refused sign-in" {
        Unending().use { github ->
            val identity = GitHubOAuthIdentity(
                OAuthConfig("id", "secret", "${github.url}/back", accessTokenUrl = github.url, userInfoUrl = github.url)
            )
            repeat(2) {
                withTimeout(PATIENCE) { shouldThrow<AuthenticationException> { identity.identify("code") } }
            }
        }
    }
})
