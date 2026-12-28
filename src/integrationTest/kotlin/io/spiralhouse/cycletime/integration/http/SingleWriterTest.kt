package io.spiralhouse.cycletime.integration.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlinx.io.readString
import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.routing.get
import java.util.concurrent.atomic.AtomicInteger
import java.net.Socket

private const val PATIENCE = 5_000

/**
 * A response is written by one coroutine at a time or not safely at all: its buffers come from a pool
 * that all connections share. Ktor's CIO pipeline used to write a 400 of its own for a chunked body it
 * could not parse, on the response the application may be writing at that moment.
 */
class SingleWriterTest : StringSpec({

    "only the application answers a request whose chunked body cannot be parsed" {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/body") {
                    // Waits for the body to fail, which is when the pipeline would have answered.
                    runCatching { call.receiveChannel().readRemaining() }
                    call.respondText("mine", status = HttpStatusCode.OK)
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            // A size that is no number, a chunk that is longer than it says, and a body that just ends.
            for (body in listOf("zz\r\n", "1\r\nabc\r\n", "32\r\nabc")) {
                val answer = Socket("127.0.0.1", port).use {
                    it.soTimeout = PATIENCE
                    it.getOutputStream().write(
                        ("POST /body HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n$body").toByteArray()
                    )
                    it.shutdownOutput()
                    it.getInputStream().readBytes().decodeToString()
                }
                answer shouldStartWith "HTTP/1.1 200"
                answer.substringAfter("\r\n\r\n") shouldBe "mine"
            }
        } finally {
            server.stop(0, 0)
        }
    }

    "a connection whose body cannot be told apart from what follows is closed, never read on" {
        val reached = AtomicInteger()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/body") {
                    runCatching { call.receiveChannel().readRemaining() }
                    call.respondText("mine")
                }
                get("/smuggled") {
                    reached.incrementAndGet()
                    call.respondText("smuggled")
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            val next = "GET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n"
            val broken = listOf(
                "chunked" to "zz\r\n",
                "chunked" to "1\r\nabc\r\n",
                "chunked" to "0\r\nabc\r\n",
                "chunked" to "f".repeat(2_000) + "\r\n",
                "chunked" to "-1\r\n",
                // No length and no framing: where the body ends cannot be known.
                "identity" to ""
            )
            for ((coding, body) in broken) withClue("$coding ${body.take(20)}") {
                val answers = Socket("127.0.0.1", port).use {
                    it.soTimeout = PATIENCE
                    // Kept alive, the sending side left open: only the server ends this connection.
                    it.getOutputStream().write(
                        "POST /body HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: $coding\r\n\r\n$body$next".toByteArray()
                    )
                    it.getInputStream().readBytes().decodeToString()
                }
                Regex("HTTP/1\\.[01] \\d{3}").findAll(answers).count() shouldBe 1
                answers shouldNotContain "smuggled"
            }
            reached.get() shouldBe 0
        } finally {
            server.stop(0, 0)
        }
    }

    "a request with both a length and a transfer encoding never reaches the application" {
        val reached = AtomicInteger()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/body") {
                    reached.incrementAndGet()
                    call.respondText(call.receiveChannel().readRemaining().readString())
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            fun answerTo(headers: String, body: String) = Socket("127.0.0.1", port).use {
                it.soTimeout = PATIENCE
                it.getOutputStream().write("POST /body HTTP/1.1\r\nHost: x\r\n$headers\r\n\r\n$body".toByteArray())
                it.getInputStream().readBytes().decodeToString()
            }
            val chunked = "2\r\nhi\r\n0\r\n\r\n"
            val next = "POST /body HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n"
            // Whether the length agrees with the chunks or not, and whatever the encoding is called.
            for ((headers, body) in listOf(
                "Content-Length: 2\r\nTransfer-Encoding: chunked" to chunked,
                "Transfer-Encoding: chunked\r\nContent-Length: 12" to chunked,
                "Content-Length: 2\r\nTransfer-Encoding: identity" to "hi"
            )) withClue(headers) {
                val answers = answerTo(headers, body + next)
                answers shouldStartWith "HTTP/1.0 400"
                Regex("HTTP/1\\.[01] \\d{3}").findAll(answers).count() shouldBe 1
            }
            reached.get() shouldBe 0

            // Either of the two alone is as welcome as ever.
            answerTo("Connection: close\r\nContent-Length: 2", "hi").substringAfter("\r\n\r\n") shouldBe "hi"
            answerTo("Connection: close\r\nTransfer-Encoding: chunked", chunked) shouldContain "hi"
            reached.get() shouldBe 2
        } finally {
            server.stop(0, 0)
        }
    }
})
