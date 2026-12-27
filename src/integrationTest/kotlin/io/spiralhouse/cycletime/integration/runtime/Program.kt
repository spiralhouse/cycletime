package io.spiralhouse.cycletime.integration.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val WAIT_SECONDS = 90L

/** The real program, run as users run it: separate processes sharing one data home. */
class Program : AutoCloseable {
    val root: Path = Files.createTempDirectory("cycletime-runtime").toRealPath()
    val home: Path = root.resolve("home")
    private val started = mutableListOf<Process>()

    /** A project folder that looks like a git checkout. */
    fun folder(name: String): Path =
        Files.createDirectories(root.resolve(name).resolve(".git")).parent

    fun builder(vararg args: String, directory: Path = root): ProcessBuilder {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("cycletime.program.classpath")
        val command = listOf(java, "-Xmx384m", "-cp", classpath, "io.spiralhouse.cycletime.cli.MainKt") + args
        return ProcessBuilder(command).directory(directory.toFile()).also {
            it.environment().apply {
                remove("CLAUDE_PROJECT_DIR")
                remove("DATABASE_URL")
                remove("HOST")
                remove("PORT")
                put("CYCLETIME_HOME", home.toString())
                put("CYCLETIME_PORT", "0")
            }
        }
    }

    data class Result(val code: Int, val out: String, val err: String)

    fun run(vararg args: String, directory: Path = root, input: String = ""): Result {
        val errors = Files.createTempFile(root, "stderr", ".txt")
        val process = builder(*args, directory = directory).redirectError(errors.toFile()).start()
        started += process
        process.outputStream.use { it.write(input.toByteArray()) }
        val out = CompletableFuture.supplyAsync { process.inputStream.readBytes().decodeToString() }
        check(process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) { "${args.toList()} did not finish" }
        return Result(process.exitValue(), out.get(), Files.readString(errors))
    }

    fun bridge(directory: Path = root): Bridge = bridge(builder("mcp", directory = directory))

    fun bridge(builder: ProcessBuilder): Bridge {
        val errors = Files.createTempFile(root, "bridge", ".txt")
        val process = builder.redirectError(errors.toFile()).start()
        synchronized(started) { started += process }
        return Bridge(process, errors)
    }

    /** Starts the server in the foreground and waits until it answers. */
    fun serve(): Process {
        val log = root.resolve("serve.txt").toFile()
        val process = builder("serve").redirectErrorStream(true).redirectOutput(log).start()
        started += process
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (server()?.first != process.pid()) {
            check(process.isAlive && System.nanoTime() < deadline) { log.readText() }
            process.waitFor(20, TimeUnit.MILLISECONDS)
        }
        return process
    }

    /** pid and port from server.json. */
    fun server(): Pair<Long, Int>? = runCatching {
        val json = Json.parseToJsonElement(Files.readString(home.resolve("server.json"))).jsonObject
        json.getValue("pid").jsonPrimitive.content.toLong() to json.getValue("port").jsonPrimitive.content.toInt()
    }.getOrNull()

    fun token(): String = Files.readString(home.resolve("token")).trim()

    fun killServer() {
        val handle = ProcessHandle.of(server()!!.first).orElseThrow()
        handle.destroyForcibly()
        handle.onExit().get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    fun http(
        path: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String = ""
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${server()!!.second}$path"))
            .method(method, HttpRequest.BodyPublishers.ofString(body))
        headers.forEach(request::header)
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    override fun close() {
        started.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor(WAIT_SECONDS, TimeUnit.SECONDS) }
        server()?.first?.let { pid ->
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly(); it.onExit().get(WAIT_SECONDS, TimeUnit.SECONDS) }
        }
        root.toFile().deleteRecursively()
    }
}

/** An agent's end of `cycletime mcp`. */
class Bridge(val process: Process, private val errors: Path) {
    private val waiting = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private var nextId = 0

    init {
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine { line ->
                // Anything but JSON-RPC on stdout breaks the protocol, so it must fail the test.
                val reply = Json.parseToJsonElement(line).jsonObject
                waiting.computeIfAbsent(reply.getValue("id").toString()) { CompletableFuture() }.complete(reply)
            }
            waiting.values.forEach { it.completeExceptionally(IllegalStateException("bridge ended")) }
        }
    }

    fun send(line: String) {
        process.outputStream.write((line + "\n").toByteArray())
        process.outputStream.flush()
    }

    fun reply(id: String): JsonObject = try {
        waiting.computeIfAbsent(id) { CompletableFuture() }.get(WAIT_SECONDS, TimeUnit.SECONDS)
    } catch (e: Exception) {
        throw AssertionError("No reply to $id. stderr:\n${Files.readString(errors)}", e)
    }

    fun request(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject {
        val id = synchronized(this) { ++nextId }
        send("""{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}""")
        return reply(id.toString())
    }

    fun initialize(): Bridge {
        val reply = request(
            "initialize",
            Json.parseToJsonElement(
                """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}"""
            ).jsonObject
        )
        check("result" in reply) { reply.toString() }
        send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        return this
    }

    /** The text of a successful tool call; a refused or failed one throws. */
    fun tool(name: String, arguments: JsonObjectBuilder.() -> Unit = {}): String {
        val reply = request(
            "tools/call",
            buildJsonObject {
                put("name", name)
                put("arguments", buildJsonObject(arguments))
            }
        )
        val result = reply["result"]?.jsonObject ?: throw AssertionError("$name: $reply")
        val text = result.getValue("content").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content
        check((result["isError"] as? JsonPrimitive)?.boolean != true) { "$name: $text" }
        return text
    }

    /** SIGKILL, as when a terminal or the whole agent is torn down. */
    fun kill() {
        process.destroyForcibly().waitFor(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /** End of input, as when an agent session finishes. */
    fun close() {
        process.outputStream.close()
        check(process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) { "the bridge did not exit" }
    }
}
