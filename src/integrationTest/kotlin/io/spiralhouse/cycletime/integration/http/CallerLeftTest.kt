package io.spiralhouse.cycletime.integration.http

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.routing.get
import io.spiralhouse.cycletime.infrastructure.http.quietWhenCallerLeaves
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.spiralhouse.cycletime.application.dto.SessionDto
import io.spiralhouse.cycletime.domain.valueobjects.SessionKey
import io.spiralhouse.cycletime.mcp.sdk.SDKSessionManager
import io.spiralhouse.cycletime.mcp.sdk.StreamableHttpHandler
import io.spiralhouse.cycletime.mcp.tools.Tool
import io.spiralhouse.cycletime.mcp.tools.ToolHandler
import io.spiralhouse.cycletime.mcp.tools.ToolProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.net.Socket
import java.util.UUID

private const val PATIENCE = 5_000L

/**
 * A caller, or the proxy in front of the server, may reset its connection at any moment. CIO then
 * cancels whatever was answering it. Needs a real server: the test engine has no connection to reset.
 */
@OptIn(InternalCoroutinesApi::class) // the only way to see a job start to cancel
class CallerLeftTest : StringSpec({

    fun errorsLogged(): ListAppender<ILoggingEvent> {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).addAppender(appender)
        return appender
    }

    fun send(port: Int, request: String): Socket = Socket("127.0.0.1", port).apply {
        getOutputStream().write(request.toByteArray())
        getOutputStream().flush()
    }

    fun Socket.reset() {
        setSoLinger(true, 0)
        close()
    }

    fun ListAppender<ILoggingEvent>.errors() = list.toList()
        .filter { it.level.isGreaterOrEqual(Level.ERROR) }
        .map { it.formattedMessage }

    /**
     * Sends [message] to a server whose sessions are [sessions], resets the connection once [started]
     * completes, then runs [afterwards] and waits for the request to be over.
     */
    suspend fun leaveDuring(
        sessions: SDKSessionManager,
        tools: List<ToolProvider>,
        message: String,
        started: CompletableDeferred<Unit>,
        afterwards: suspend () -> Unit
    ) {
        val handler = StreamableHttpHandler(sessions, tools)
        val connectionLost = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                post("/mcp") {
                    // This job is a child of the connection's, which is what CIO cancels.
                    currentCoroutineContext().job.invokeOnCompletion(onCancelling = true) {
                        connectionLost.complete(Unit)
                    }
                    currentCoroutineContext().job.invokeOnCompletion { finished.complete(Unit) }
                    handler.handlePost(call)
                }
            }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().first().port
            val caller = send(
                port,
                "POST /mcp HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${message.length}\r\n\r\n$message"
            )
            withTimeout(PATIENCE) { started.await() }
            caller.reset()
            withTimeout(PATIENCE) { connectionLost.await() }
            afterwards()
            withTimeout(PATIENCE) { finished.await() }
        } finally {
            server.stop(0, 0)
        }
    }

    fun session() = mockk<SessionDto> { every { sessionKey } returns SessionKey(UUID.randomUUID().toString()) }

    "a tool call that has arrived is carried out although the caller resets the connection" {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var written = false
        val slowWrite = Tool("write", "Writes slowly", JsonObject(emptyMap()), ToolHandler.Async {
            started.complete(Unit)
            release.await()
            written = true
            Result.success(JsonPrimitive("done"))
        })
        val provider = object : ToolProvider {
            override val namespace = "slow"
            override fun getAsyncTools() = listOf(slowWrite)
        }
        val sessions = mockk<SDKSessionManager>()
        coEvery { sessions.getOrCreateSession(any()) } returns session()
        val log = errorsLogged()

        leaveDuring(
            sessions,
            listOf(provider),
            """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"slow_write"}}""",
            started
        ) { release.complete(Unit) }

        written shouldBe true
        log.errors().shouldBeEmpty()
    }

    "a caller who leaves before the request is taken up is not logged as an error" {
        val started = CompletableDeferred<Unit>()
        val sessions = mockk<SDKSessionManager>()
        coEvery { sessions.getOrCreateSession(any()) } coAnswers {
            started.complete(Unit)
            awaitCancellation()
        }
        val log = errorsLogged()

        leaveDuring(sessions, emptyList(), """{"jsonrpc":"2.0","id":1,"method":"ping"}""", started) {}

        log.errors().shouldBeEmpty()
    }

    "a cancelled request that was never answered is not logged as an error" {
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val log = errorsLogged()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            quietWhenCallerLeaves()
            // Its own coroutine scope wraps the later phases, and fails if it is cancelled.
            install(StatusPages) { exception<IllegalStateException> { _, _ -> } }
            // Stands for any plugin that suspends while answering: Ktor then fails to send its own 500
            // for the cancelled request, and logs that as an error.
            sendPipeline.intercept(ApplicationSendPipeline.Before) { yield() }
            routing {
                get("/waits") {
                    // Completes once the engine has dealt with, and logged, the way the request ended.
                    currentCoroutineContext().job.parent?.invokeOnCompletion { finished.complete(Unit) }
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
        }.start()
        try {
            val caller = send(server.engine.resolvedConnectors().first().port, "GET /waits HTTP/1.1\r\nHost: x\r\n\r\n")
            withTimeout(PATIENCE) { started.await() }
            caller.reset()
            withTimeout(PATIENCE) { finished.await() }
        } finally {
            server.stop(0, 0)
        }

        log.errors().shouldBeEmpty()
    }
})
