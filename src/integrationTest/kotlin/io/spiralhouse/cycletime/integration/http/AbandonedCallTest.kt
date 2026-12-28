package io.spiralhouse.cycletime.integration.http

import com.sun.management.HotSpotDiagnosticMXBean
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.spiralhouse.cycletime.application.dto.SessionDto
import io.spiralhouse.cycletime.domain.valueobjects.SessionKey
import io.spiralhouse.cycletime.mcp.sdk.SDKSessionManager
import io.spiralhouse.cycletime.mcp.sdk.StreamableHttpConfig
import io.spiralhouse.cycletime.mcp.sdk.StreamableHttpHandler
import io.spiralhouse.cycletime.mcp.tools.Tool
import io.spiralhouse.cycletime.mcp.tools.ToolHandler
import io.spiralhouse.cycletime.mcp.tools.ToolProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

private const val PATIENCE = 5_000L
/** Unlike any other size in the heap, so that the dump below can tell the answer apart. */
private const val ANSWER_CHARS = 1_000_003
private const val CALL = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"test_work"}}"""

/** Diagnosis: the way from the roots of the garbage collector to the answer, from a dump of this heap. */
private fun whatHolds(length: Int): String {
    val directory = Files.createTempDirectory("held-answer").toFile()
    return try {
        val dump = File(directory, "heap.hprof")
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java).dumpHeap(dump.path, true)
        val script = File(directory, "heap_path.py")
        script.writeText(checkNotNull(object {}.javaClass.getResource("/heap_path.py")).readText())
        val analysis = ProcessBuilder("python3", "-I", script.path, dump.path, length.toString())
            .redirectErrorStream(true).start()
        analysis.inputStream.readBytes().decodeToString().also(::println)
    } finally {
        directory.deleteRecursively()
    }
}

private fun collections(): Map<String, Long> =
    ManagementFactory.getGarbageCollectorMXBeans().associate { it.name to it.collectionCount }

private val pathPrinted = mutableSetOf<String>()

/** Diagnosis: one line about a repetition, and at the first one held of each form, what holds it. */
private fun report(name: String, held: Boolean, before: Map<String, Long>, length: Int) {
    val ran = collections().map { (collector, count) -> "$collector +${count - (before[collector] ?: 0)}" }
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
    println(
        "EXPERIMENT $name: held=$held, collections: ${ran.joinToString()}, heap used ${heap.used / 1_000_000} " +
            "of ${heap.max / 1_000_000} MB, ${System.getProperty("java.vm.vendor")} " +
            "${System.getProperty("java.version")}, ${Runtime.getRuntime().availableProcessors()} processors, " +
            ManagementFactory.getRuntimeMXBean().inputArguments.filter { it.startsWith("-X") }.joinToString(" ")
    )
    if (held && pathPrinted.add(name.substringBefore(' '))) whatHolds(length)
}

/** What happens to work whose caller has gone: it is carried out, so it must stay within bounds. */
class AbandonedCallTest : StringSpec({

    fun handler(config: StreamableHttpConfig, work: suspend () -> String): StreamableHttpHandler {
        val sessions = mockk<SDKSessionManager>()
        val session = mockk<SessionDto> { every { sessionKey } returns SessionKey(UUID.randomUUID().toString()) }
        coEvery { sessions.getOrCreateSession(any()) } returns session
        val tool = Tool("work", "Works", JsonObject(emptyMap()), ToolHandler.Async {
            Result.success(JsonPrimitive(work()))
        })
        val provider = object : ToolProvider {
            override val namespace = "test"
            override fun getAsyncTools() = listOf(tool)
        }
        return StreamableHttpHandler(sessions, listOf(provider), config = config)
    }

    suspend fun serving(handler: StreamableHttpHandler, block: suspend (Int) -> Unit) {
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(ContentNegotiation) { json() }
            routing { post("/mcp") { handler.handlePost(call) } }
        }.start()
        try {
            block(server.engine.resolvedConnectors().first().port)
        } finally {
            server.stop(0, 0)
        }
    }

    fun call(port: Int): Socket = Socket("127.0.0.1", port).apply {
        soTimeout = PATIENCE.toInt()
        getOutputStream().write(
            ("POST /mcp HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${CALL.length}\r\n\r\n$CALL").toByteArray()
        )
        getOutputStream().flush()
    }

    fun Socket.answer(): String = use { getInputStream().readBytes().decodeToString() }

    fun Socket.reset() {
        setSoLinger(true, 0)
        close()
    }

    // AN EXPERIMENT, to be taken out again: it prints, and does not fail. "old" is the test as it was,
    // "new" the form with the value read once; they take turns.
    for (repetition in 1..10) {
        "EXPERIMENT old #$repetition" {
            val runs = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var result: WeakReference<String>? = null
            val handler = handler(StreamableHttpConfig()) {
                runs.incrementAndGet()
                started.complete(Unit)
                release.await()
                String(CharArray(1_000_000) { 'x' }).also { result = WeakReference(it) }
            }

            val collectionsBefore = collections()
            serving(handler) { port ->
                val caller = call(port)
                withTimeout(PATIENCE) { started.await() }
                caller.reset()
                release.complete(Unit)
                withTimeout(PATIENCE) { handler.awaitIdle() }
                repeat(100) { if (result?.get() != null) System.gc() }
                try {
                    (result?.get() != null).shouldBeFalse()
                    report("old #$repetition", false, collectionsBefore, 1_000_000)
                } catch (e: AssertionError) {
                    report("old #$repetition", true, collectionsBefore, 1_000_000)
                }
            }

            runs.get() shouldBe 1
        }

        "EXPERIMENT new #$repetition" {
            val runs = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var result: WeakReference<String>? = null
            val handler = handler(StreamableHttpConfig()) {
                runs.incrementAndGet()
                started.complete(Unit)
                release.await()
                String(CharArray(ANSWER_CHARS) { 'x' }).also { result = WeakReference(it) }
            }

            val collectionsBefore = collections()
            serving(handler) { port ->
                val caller = call(port)
                withTimeout(PATIENCE) { started.await() }
                caller.reset()
                release.complete(Unit)
                withTimeout(PATIENCE) { handler.awaitIdle() }
                repeat(100) { if (result?.get() != null) System.gc() }
                val held = result?.get() != null
                report("new #$repetition", held, collectionsBefore, ANSWER_CHARS)
            }

            runs.get() shouldBe 1
        }
    }

    // What holds the answer just after the call is done, if a single collection does not take it.
    for (repetition in 1..5) {
        "EXPERIMENT holder #$repetition" {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var result: WeakReference<String>? = null
            val handler = handler(StreamableHttpConfig()) {
                started.complete(Unit)
                release.await()
                String(CharArray(ANSWER_CHARS) { 'x' }).also { result = WeakReference(it) }
            }

            serving(handler) { port ->
                val caller = call(port)
                withTimeout(PATIENCE) { started.await() }
                caller.reset()
                release.complete(Unit)
                withTimeout(PATIENCE) { handler.awaitIdle() }
                System.gc()
                val held = result?.get() != null
                println("EXPERIMENT holder #$repetition: held after one collection=$held")
                if (held && pathPrinted.add("holder")) whatHolds(ANSWER_CHARS)
            }
        }
    }

    "work whose caller has gone is done once and its answer is not kept" {
        val runs = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var result: WeakReference<String>? = null
        val handler = handler(StreamableHttpConfig()) {
            runs.incrementAndGet()
            started.complete(Unit)
            release.await()
            String(CharArray(ANSWER_CHARS) { 'x' }).also { result = WeakReference(it) }
        }

        serving(handler) { port ->
            val caller = call(port)
            withTimeout(PATIENCE) { started.await() }
            caller.reset()
            release.complete(Unit)
            withTimeout(PATIENCE) { handler.awaitIdle() }
            repeat(100) { if (result?.get() != null) System.gc() }
            val held = result?.get() != null
            withClue(if (held) whatHolds(ANSWER_CHARS) else "") { held.shouldBeFalse() }
        }

        runs.get() shouldBe 1
    }

    "abandoned work keeps its place among a caller's calls until it is done" {
        val runs = AtomicInteger()
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val handler = handler(StreamableHttpConfig(maxCallsPerCaller = 2, sessionCreationMaxPerWindow = 100)) {
            runs.incrementAndGet()
            started.send(Unit)
            release.await()
            "done"
        }

        serving(handler) { port ->
            repeat(2) {
                val caller = call(port)
                withTimeout(PATIENCE) { started.receive() }
                caller.reset()
            }

            repeat(20) { call(port).answer() shouldContain "429" }
            runs.get() shouldBe 2

            release.complete(Unit)
            withTimeout(PATIENCE) { handler.awaitIdle() }
            call(port).answer() shouldContain "done"
        }
    }

    "a call that takes too long is stopped and says that its effect is unknown" {
        val handler = handler(StreamableHttpConfig(callTimeout = 100.milliseconds)) { awaitCancellation() }

        serving(handler) { port ->
            call(port).answer() shouldContain "Check whether it took effect"
            withTimeout(PATIENCE) { handler.awaitIdle() }
        }
    }

    "waiting for the server to be idle lasts as long as a call runs" {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val handler = handler(StreamableHttpConfig()) {
            started.complete(Unit)
            release.await()
            "done"
        }

        serving(handler) { port ->
            val caller = call(port)
            withTimeout(PATIENCE) { started.await() }
            coroutineScope {
                val idle = async(start = CoroutineStart.UNDISPATCHED) { handler.awaitIdle() }
                idle.isCompleted.shouldBeFalse()
                release.complete(Unit)
                withTimeout(PATIENCE) { idle.await() }
            }
            caller.close()
        }
    }
})
