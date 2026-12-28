package io.spiralhouse.cycletime.integration.http

import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.Socket
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.RequestAuthenticator
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.http.BodyLimits
import io.spiralhouse.cycletime.infrastructure.http.installRequestBodyLimit
import io.spiralhouse.cycletime.application.context.Principal

private const val KB = 1024
private const val MB = 1024 * KB

/** A body sent without saying how long it is. */
private class Streamed(private val bytes: Int) : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.Text.Plain

    override suspend fun writeTo(channel: ByteWriteChannel) {
        channel.writeFully(ByteArray(bytes) { 'a'.code.toByte() })
        channel.flush()
    }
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

    "a body that does not declare its length is counted while it is read" {
        server {
            client.post("/oauth/token") { setBody(Streamed(16 * KB)) }.bodyAsText() shouldBe (16 * KB).toString()
            client.post("/oauth/token") { setBody(Streamed(5 * MB)) }.status shouldBe
                HttpStatusCode.PayloadTooLarge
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

    "a chunked upload to /mcp is held to the same limit" {
        server {
            client.post("/mcp") { setBody(Streamed(4 * MB)) }.status shouldBe HttpStatusCode.OK
            client.post("/mcp") { setBody(Streamed(4 * MB + 1)) }.status shouldBe HttpStatusCode.PayloadTooLarge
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

    "a body that never finishes is given up on" {
        listening(BodyLimits(readTimeout = 200.milliseconds)) { port, _ ->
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
