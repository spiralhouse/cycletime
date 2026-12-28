package io.spiralhouse.cycletime.billing

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.runBlocking
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.Socket
import java.nio.file.Files

/**
 * The webhook as the running team server has it: the real routes and limits on a real connection.
 * Every caller here has one address, as behind a proxy that does not say who is calling.
 */
class WebhookAllowanceTest : StringSpec({

    val directory = Files.createTempDirectory("cycletime-webhook")
    val settings = RuntimeSettings.fromEnvironment(mapOf("CYCLETIME_MODE" to "team"), home = DataHome(directory))
    val config = TeamModeConfig("http://localhost", "s".repeat(32), "id", "secret")
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        attributes.put(TeamServerFactory) { database, time ->
            val stripe = StripeSettings("sk_test_fake", FakeStripe.WEBHOOK_SECRET)
            TeamServer(config, database, time, FakeGitHub(), stripe)
        }
        module(ServerContext.create(settings))
    }.start()
    val port = runBlocking { server.engine.resolvedConnectors().first().port }

    afterSpec {
        server.stop(0, 0)
        directory.toFile().deleteRecursively()
    }

    /** Announces [announced] bytes and sends [body]; the connection stays open. */
    fun post(signature: String?, body: String, announced: Int = body.length): Socket = Socket("127.0.0.1", port).apply {
        soTimeout = 8_000
        val header = signature?.let { "Stripe-Signature: $it\r\n" }.orEmpty()
        getOutputStream().write(
            ("POST /billing/webhook HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n$header" +
                "Content-Type: application/json\r\nContent-Length: $announced\r\n\r\n$body").toByteArray()
        )
        getOutputStream().flush()
    }

    fun Socket.statusLine(): String = getInputStream().bufferedReader().readLine().orEmpty()

    fun deliver(): String {
        val body = """{"id":"evt_${System.nanoTime()}","type":"invoice.paid","livemode":false,""" +
            """"data":{"object":{"customer":"cus_nobody","pad":"${"x".repeat(40_000)}"}}}"""
        val signature = StripeSignature.sign(FakeStripe.WEBHOOK_SECRET, System.currentTimeMillis() / 1000, body)
        return post(signature, body).use { it.statusLine() }
    }

    val forged = "t=1,v1=${"0".repeat(64)}"

    "a delivery without a well-formed signature is refused before its body is read" {
        for (signature in listOf(null, "", "v1=${"0".repeat(64)}", "t=1,v1=short", "t=now,v1=${"0".repeat(64)}")) {
            // Nothing of the announced body is ever sent.
            post(signature, "", announced = 40_000).use { it.statusLine() shouldContain " 400 " }
        }
    }

    "a broken chunked body, refused before it is read, is no error of the server" {
        val log = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        root.addAppender(log)
        try {
            repeat(100) {
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 8_000
                    socket.getOutputStream().write(
                        ("POST /billing/webhook HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n32\r\nabc").toByteArray()
                    )
                    socket.shutdownOutput()
                    // Ktor may drop the connection here before anything is said; it must not say 500.
                    socket.getInputStream().readBytes().decodeToString() shouldNotContain " 500 "
                }
            }
        } finally {
            root.detachAppender(log)
        }
        log.list.toList().filter { it.level.isGreaterOrEqual(Level.ERROR) }.map { it.formattedMessage }
            .shouldBeEmpty()
    }

    "uploads that only look signed cannot keep a real delivery out" {
        val strangers = (1..40).map { post(forged, "a".repeat(900_000), announced = 1_000_000) }
        try {
            repeat(5) { deliver() shouldContain " 200 " }
        } finally {
            strangers.forEach(Socket::close)
        }
    }

    "a webhook body has only a few seconds to arrive" {
        post(forged, "a".repeat(20_000), announced = 40_000).use { it.statusLine() shouldContain " 408 " }
    }
})
