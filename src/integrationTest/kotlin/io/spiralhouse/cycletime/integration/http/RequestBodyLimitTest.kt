package io.spiralhouse.cycletime.integration.http

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.Socket
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.RequestAuthenticator
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.http.BodyLimits
import io.spiralhouse.cycletime.infrastructure.http.installRequestBodyLimit
import io.spiralhouse.cycletime.infrastructure.http.webhook
import io.spiralhouse.cycletime.application.context.Principal

private const val KB = 1024
private const val MB = 1024 * KB

private const val H2C =
    "Connection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAoAAAAAIAAAAA\r\n"
private const val WEBSOCKET = "Connection: Upgrade\r\nUpgrade: websocket\r\n"

private fun chunked(path: String, bytes: Int): String =
    "POST $path HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" +
        "${bytes.toString(16)}\r\n${"a".repeat(bytes)}\r\n0\r\n\r\n"

/** Sends [requests] down one connection and returns the status of every answer until it goes quiet. */
private fun statuses(port: Int, requests: String): List<Int> = Socket("127.0.0.1", port).use { socket ->
    // A server that refuses may close before everything is written.
    runCatching { socket.getOutputStream().apply { write(requests.toByteArray()) }.flush() }
    val expected = requests.split(" HTTP/1.1\r\n").size - 1
    socket.soTimeout = 15_000
    val received = StringBuilder()
    val buffer = ByteArray(4096)
    fun found() = Regex("HTTP/1\\.1 (\\d{3})").findAll(received).map { it.groupValues[1].toInt() }.toList()
    runCatching {
        while (found().size < expected) {
            val count = socket.getInputStream().read(buffer)
            if (count < 0) break
            received.append(String(buffer, 0, count))
        }
    }
    found()
}

/** Sends [request], says there is nothing more to come, and returns the answer. */
private fun cutOff(port: Int, request: String): String = Socket("127.0.0.1", port).use { socket ->
    socket.soTimeout = 15_000
    socket.getOutputStream().write(request.toByteArray())
    socket.shutdownOutput()
    val buffer = ByteArray(4096)
    String(buffer, 0, socket.getInputStream().read(buffer).coerceAtLeast(0))
}

private fun Application.wire(limits: BodyLimits): () -> Long {
    val security = Security(RunMode.TEAM)
    security.addAuthenticator(RequestAuthenticator {
        Authenticated(Principal("u", "U", setOf("t"), isLocalOwner = false))
    })
    security.allowPublicPrefix("/oauth/")
    security.allowPublic("/hook")
    installSecurity(security)
    val held = installRequestBodyLimit(security, limits)
    routing {
        listOf("/oauth/token", "/hook", "/mcp", "/api/thing").forEach { path ->
            post(path) { call.respondText(call.receiveText().length.toString()) }
        }
        webhook("/webhooks/tracker", { true }) { call.respondText(call.receiveText().length.toString()) }
        get("/hook") { call.respondText("ok") }
        post("/oauth/form") { call.respondText(call.receiveParameters()["a"].orEmpty()) }
    }
    return held
}

private fun server(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
    application { wire(BodyLimits()) }
    block()
}

private suspend fun ApplicationTestBuilder.send(path: String, bytes: Int): HttpResponse =
    client.post(path) { setBody("a".repeat(bytes)) }

class RequestBodyLimitTest : StringSpec({

    "each kind of path takes up to its limit, whole, and not a byte more" {
        server {
            for ((path, limit) in listOf("/oauth/token" to 16 * KB, "/api/thing" to MB, "/mcp" to 4 * MB)) {
                send(path, limit).bodyAsText() shouldBe limit.toString()
                val refused = send(path, limit + 1)
                refused.status shouldBe HttpStatusCode.PayloadTooLarge
                refused.headers[HttpHeaders.Connection] shouldBe "close"
            }
        }
    }

    "a chunked body is counted while it is read" {
        listening(BodyLimits()) { port, _ ->
            statuses(port, chunked("/oauth/token", 16 * KB)) shouldBe listOf(200)
            statuses(port, chunked("/oauth/token", 16 * KB + 1)) shouldBe listOf(413)
            statuses(port, chunked("/mcp", 4 * MB)) shouldBe listOf(200)
            statuses(port, chunked("/mcp", 4 * MB + 1)) shouldBe listOf(413)
        }
    }

    "a body that stops before its end is refused, not taken for a whole one" {
        listening(BodyLimits()) { port, _ ->
            val head = "POST /oauth/form HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\n"
            val whole = cutOff(port, "${head}Content-Length: 7\r\n\r\na=hello")
            whole shouldContain " 200 "
            whole shouldContain "hello"
            val broken = mapOf(
                "length" to "Content-Length: 50\r\n\r\na=hello",
                "inside a chunk" to "Transfer-Encoding: chunked\r\n\r\n32\r\na=hello"
            )
            for ((where, rest) in broken) withClue(where) {
                val answer = cutOff(port, head + rest)
                answer shouldContain " 400 "
                answer shouldNotContain "hello"
            }
        }
    }

    "a request to upgrade without a body is answered at once, not waited on" {
        listening(BodyLimits(readTimeout = 20.seconds)) { port, _ ->
            for (upgrade in listOf(H2C, WEBSOCKET)) {
                for (method in listOf("GET", "POST")) {
                    for (length in listOf("", "Content-Length: 0\r\n")) {
                        val started = System.nanoTime()
                        val head = "$method /hook HTTP/1.1\r\nHost: localhost\r\n$upgrade$length\r\n"
                        statuses(port, head) shouldBe listOf(200)
                        (System.nanoTime() - started < 10_000_000_000) shouldBe true
                    }
                }
            }
        }
    }

    "what follows an upgrade request is an ordinary request, held to the same limits" {
        listening(BodyLimits()) { port, _ ->
            val first = "POST /hook HTTP/1.1\r\nHost: localhost\r\n$H2C\r\n"
            val small = "POST /hook HTTP/1.1\r\nHost: localhost\r\nContent-Length: 3\r\n\r\nabc"
            val huge = "POST /oauth/token HTTP/1.1\r\nHost: localhost\r\nContent-Length: 20000000\r\n\r\n"
            statuses(port, first + small) shouldBe listOf(200, 200)
            statuses(port, first + huge) shouldBe listOf(200, 413)
        }
    }

    "a body sent with an upgrade request is still limited" {
        listening(BodyLimits()) { port, _ ->
            for (upgrade in listOf(H2C, WEBSOCKET)) {
                val head = "POST /oauth/token HTTP/1.1\r\nHost: localhost\r\n$upgrade"
                statuses(port, head + "Content-Length: 3\r\n\r\nabc") shouldBe listOf(200)
                statuses(port, head + "Content-Length: 20000000\r\n\r\n") shouldBe listOf(413)
            }
        }
    }

    "another spelling of a path does not buy a larger limit" {
        server {
            send("/oauth/%74oken", 16 * KB + 1).status shouldBe HttpStatusCode.PayloadTooLarge
        }
    }

    "a form still reads its fields" {
        server {
            client.post("/oauth/form") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("a=hello+there&b=2")
            }.bodyAsText() shouldBe "hello there"
        }
    }

    "large bodies held at once are capped, small ones still get through, and room comes back" {
        listening(BodyLimits(anonymousBudget = 100L * KB, readTimeout = 5.seconds)) { port, held ->
            val first = Upload(port, "/hook", 90 * KB)
            waitFor { held() == 90L * KB - 16 * KB }
            status(port, "/hook", 90 * KB) shouldBe 503
            status(port, "/oauth/token", 100) shouldBe 200
            status(port, "/api/thing", 90 * KB) shouldBe 200
            first.finish() shouldBe 200
            waitFor { held() == 0L }
            status(port, "/hook", 90 * KB) shouldBe 200
        }
    }

    "one address may hold only so many large anonymous bodies, however many small ones it sends" {
        listening(BodyLimits(anonymousPerAddress = 1, readTimeout = 5.seconds)) { port, held ->
            val first = Upload(port, "/hook", 90 * KB)
            waitFor { held() == 90L * KB - 16 * KB }
            status(port, "/hook", 90 * KB) shouldBe 429
            status(port, "/hook", 100) shouldBe 200
            first.finish() shouldBe 200
        }
    }

    "large uploads elsewhere, from the same address, do not hold up a webhook" {
        listening(BodyLimits(anonymousBudget = 100L * KB, anonymousPerAddress = 1)) { port, held ->
            val first = Upload(port, "/hook", 90 * KB)
            waitFor { held() == 90L * KB - 16 * KB }
            status(port, "/hook", 90 * KB) shouldBe 429
            status(port, "/webhooks/tracker", 90 * KB) shouldBe 200
            first.finish() shouldBe 200
        }
    }

    "a body that never finishes is given up on" {
        listening(BodyLimits(anonymousReadTimeout = 200.milliseconds)) { port, _ ->
            Upload(port, "/oauth/token", 100).response() shouldBe 408
        }
    }
})

/** A request whose body is sent up to the last byte and then left open. */
private class Upload(port: Int, path: String, bytes: Int) {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 30_000 }

    init {
        val head = "POST $path HTTP/1.1\r\nHost: localhost\r\nContent-Length: ${bytes + 1}\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray())
            write(ByteArray(bytes) { 'a'.code.toByte() })
            flush()
        }
    }

    fun finish(): Int {
        socket.getOutputStream().apply {
            write('a'.code)
            flush()
        }
        return response()
    }

    fun response(): Int = socket.use {
        it.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
    }
}

private fun status(port: Int, path: String, bytes: Int): Int = Upload(port, path, bytes - 1).finish()

private fun waitFor(condition: () -> Boolean) {
    while (!condition()) Thread.onSpinWait()
}

/** Over real sockets: the test engine hands a body to the server only once it is complete. */
private suspend fun listening(limits: BodyLimits, block: suspend (port: Int, held: () -> Long) -> Unit) {
    var held: () -> Long = { 0L }
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { held = wire(limits) }
    server.start(wait = false)
    try {
        block(server.engine.resolvedConnectors().first().port, held)
    } finally {
        server.stop(0, 0)
    }
}
