package io.spiralhouse.cycletime.cli.bridge

import io.spiralhouse.cycletime.cli.ServerInfo
import io.spiralhouse.cycletime.cli.legacyDatabaseNotice
import io.spiralhouse.cycletime.infrastructure.auth.LocalSecrets
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.presence.CLIENT_PROCESS_HEADER
import io.spiralhouse.cycletime.infrastructure.presence.CLIENT_SESSION_HEADER
import io.spiralhouse.cycletime.infrastructure.presence.ClientProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val PROTOCOL_VERSION = "2025-06-18"
private const val REQUEST_TIMEOUT_MILLIS = 300_000
private const val ATTEMPTS = 4
private const val DRAIN_SECONDS = 30L
private const val PARSE_ERROR = -32700
private const val INVALID_REQUEST = -32600
private const val SERVER_ERROR = -32000

/** Methods that change nothing, so sending one twice is harmless. */
private val READ_ONLY = setOf(
    "initialize", "ping", "tools/list", "resources/list", "resources/read",
    "resources/templates/list", "prompts/list", "prompts/get"
)

/** What the server said, or why it could not. */
private sealed interface Outcome {
    data class Answer(val body: JsonObject?) : Outcome
    data class Failed(val message: String, val unknownResult: Boolean = false) : Outcome
}

/**
 * `cycletime mcp`: newline-delimited JSON-RPC on stdin and stdout, relayed to the shared server.
 *
 * A request is sent again only when the server certainly did not act on it. One that was under
 * way when the server died is answered with an error that says so, never repeated.
 */
class McpBridge(
    private val home: DataHome,
    private val starter: ServerStarter,
    private val workspace: Path,
    private val input: InputStream,
    private val output: OutputStream,
    private val log: (String) -> Unit
) {
    private val clientSession = UUID.randomUUID().toString()
    private val process = ClientProcess.current().toString()
    private val writeLock = Any()
    private val sessionLock = Any()

    /** Guarded by [sessionLock]. */
    private var sessionId: String? = null
    private var sessionServer: String? = null
    @Volatile
    private var initialize: JsonObject? = null
    private val closed = AtomicBoolean()

    fun run() {
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        // Warm up, so that the first request does not wait for the whole start.
        executor.execute { runCatching { starter.ensure() }.onFailure { log(it.message.orEmpty()) } }
        legacyDatabaseNotice(workspace, home)?.let(log)
        Runtime.getRuntime().addShutdownHook(Thread { close() })
        input.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            if (line.isNotBlank()) executor.execute { handle(line) }
        }
        executor.shutdown()
        executor.awaitTermination(DRAIN_SECONDS, TimeUnit.SECONDS)
        close()
    }

    private fun handle(line: String) {
        val message = runCatching { Json.parseToJsonElement(line) }.getOrNull()
        if (message == null) {
            write(error(JsonNull, PARSE_ERROR, "Parse error"))
            return
        }
        if (message is JsonArray) {
            if (message.isEmpty()) {
                write(error(JsonNull, INVALID_REQUEST, "Empty batch"))
                return
            }
            val replies = message.mapNotNull(::answer)
            if (replies.isNotEmpty()) write(buildJsonArray { replies.forEach { add(it) } })
        } else {
            answer(message)?.let(::write)
        }
    }

    /** The reply owed for [message]: none for a notification or for a response of the client's. */
    private fun answer(message: JsonElement): JsonObject? {
        if (message !is JsonObject) return error(JsonNull, INVALID_REQUEST, "Not a request")
        val method = (message["method"] as? JsonPrimitive)?.contentOrNull
        val id = message["id"]
        if (method == null) {
            val isResponse = "result" in message || "error" in message
            return if (isResponse) null else error(id ?: JsonNull, INVALID_REQUEST, "No method")
        }
        return try {
            if (id == null) {
                notify(message)
                null
            } else {
                reply(id, method, call(message, method))
            }
        } catch (e: Exception) {
            log("$method failed: $e")
            id?.let { error(it, SERVER_ERROR, "CycleTime bridge: ${e.message}") }
        }
    }

    private fun reply(id: JsonElement, method: String, outcome: Outcome): JsonObject = when (outcome) {
        is Outcome.Answer -> {
            val body = outcome.body
            if (body == null) {
                error(id, SERVER_ERROR, "The CycleTime server sent no answer")
            } else {
                val fixed = JsonObject(body + ("id" to id))
                if (method == "initialize") addNotice(fixed) else fixed
            }
        }
        is Outcome.Failed -> if (outcome.unknownResult && method == "tools/call") {
            // As a tool result, so that the agent reads it and checks before going on.
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", buildJsonObject {
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", outcome.message)
                        })
                    })
                    put("isError", true)
                })
            }
        } else {
            error(id, SERVER_ERROR, outcome.message)
        }
    }

    private fun addNotice(reply: JsonObject): JsonObject {
        val result = reply["result"] as? JsonObject ?: return reply
        val notice = legacyDatabaseNotice(workspace, home) ?: return reply
        val earlier = (result["instructions"] as? JsonPrimitive)?.contentOrNull
        val instructions = listOfNotNull(earlier, "Tell the user: $notice").joinToString("\n")
        return JsonObject(reply + ("result" to JsonObject(result + ("instructions" to JsonPrimitive(instructions)))))
    }

    private fun notify(message: JsonObject) {
        // A notification is not worth starting a server for.
        val server = starter.current() ?: return
        val session = synchronized(sessionLock) { sessionId.takeIf { sessionServer == server.startedAt } }
        runCatching { post(server, message, session) }
    }

    private fun call(message: JsonObject, method: String): Outcome {
        var problem = "The CycleTime server could not be reached"
        repeat(ATTEMPTS) { attempt ->
            val server = try {
                starter.ensure()
            } catch (e: ServerStartFailed) {
                return Outcome.Failed(
                    "CycleTime's server could not be started: ${e.message}\nLog: ${home.logs.resolve("cycletime.log")}"
                )
            }
            try {
                val session = if (method == "initialize") null else session(server)
                val response = post(server, message, session)
                when {
                    response.status in 200..299 -> {
                        remember(server, message, method, response)
                        return Outcome.Answer(parse(response.body))
                    }
                    // The server refused these before doing anything, so they may be sent again.
                    response.status == 401 && "www-authenticate" !in response.headers -> forget(session)
                    response.status == 404 && session != null -> forget(session)
                    response.status == 429 -> Thread.sleep(RETRY_PAUSE_MILLIS * (attempt + 1))
                    else -> return Outcome.Failed(
                        "CycleTime refused the request (HTTP ${response.status}): ${reason(response.body)}"
                    )
                }
                problem = "CycleTime refused the request (HTTP ${response.status}): ${reason(response.body)}"
            } catch (e: NotSent) {
                problem = "${e.message}: ${e.cause?.message}"
                Thread.sleep(RETRY_PAUSE_MILLIS * (attempt + 1))
            } catch (e: ResultUnknown) {
                log("$method: ${e.message}")
                if (method !in READ_ONLY) {
                    return Outcome.Failed(
                        "CycleTime's server stopped while handling this request, so it is not known whether " +
                            "the change was made. Check the current state (for example, list the tasks) " +
                            "before doing it again.",
                        unknownResult = true
                    )
                }
                problem = e.message.orEmpty()
                Thread.sleep(RETRY_PAUSE_MILLIS * (attempt + 1))
            }
        }
        return Outcome.Failed(problem)
    }

    /** The HTTP session for [server], opening a new one if the server or the session changed. */
    private fun session(server: ServerInfo): String? = synchronized(sessionLock) {
        if (sessionServer != server.startedAt) {
            sessionId = null
            sessionServer = server.startedAt
        }
        val greeting = initialize
        if (sessionId == null && greeting != null) {
            val again = JsonObject(greeting + ("id" to JsonPrimitive("cycletime-bridge")))
            val response = post(server, again, null)
            sessionId = response.headers["mcp-session-id"]
            if (sessionId != null) {
                val ready = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", "notifications/initialized")
                }
                runCatching { post(server, ready, sessionId) }
            }
        }
        sessionId
    }

    private fun remember(server: ServerInfo, message: JsonObject, method: String, response: HttpReply) {
        val given = response.headers["mcp-session-id"]
        synchronized(sessionLock) {
            if (method == "initialize") {
                initialize = message
                sessionServer = server.startedAt
                sessionId = given
            } else if (sessionId == null && sessionServer == server.startedAt) {
                sessionId = given
            }
        }
    }

    private fun forget(session: String?) = synchronized(sessionLock) {
        if (sessionId == session) sessionId = null
    }

    private fun headers(session: String?): Map<String, String> {
        val token = LocalSecrets.read(home.tokenFile)
            ?: throw IOException("No access token at ${home.tokenFile}")
        return buildMap {
            put("Authorization", "Bearer $token")
            put("Content-Type", "application/json")
            put("Accept", "application/json, text/event-stream")
            put("MCP-Protocol-Version", PROTOCOL_VERSION)
            put("X-CycleTime-Workspace", encodeHeader(workspace))
            put(CLIENT_SESSION_HEADER, clientSession)
            put(CLIENT_PROCESS_HEADER, process)
            session?.let { put("Mcp-Session-Id", it) }
        }
    }

    private fun post(server: ServerInfo, message: JsonObject, session: String?): HttpReply =
        LoopbackHttp.post(server.port, "/mcp", headers(session), message.toString(), REQUEST_TIMEOUT_MILLIS)

    /** Tells the server this session is over, so that its claimed tasks are free again. */
    private fun close() {
        if (!closed.compareAndSet(false, true)) return
        val server = starter.current() ?: return
        runCatching {
            LoopbackHttp.post(server.port, "/api/session/release", headers(null), "", CLOSE_TIMEOUT_MILLIS)
        }
    }

    private fun parse(body: String): JsonObject? {
        // The server may answer as a one-event stream.
        val json = body.lineSequence().firstOrNull { it.startsWith("data:") }?.removePrefix("data:") ?: body
        return runCatching { Json.parseToJsonElement(json.trim()) as? JsonObject }.getOrNull()
    }

    private fun reason(body: String): String =
        (parse(body)?.get("error") as? JsonPrimitive)?.contentOrNull ?: body.take(MAX_REASON)

    private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }

    private fun write(message: JsonElement) {
        val line = (message.toString() + "\n").toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            // The client may already be gone; there is nobody left to tell.
            runCatching {
                output.write(line)
                output.flush()
            }
        }
    }

    private companion object {
        const val RETRY_PAUSE_MILLIS = 100L
        const val CLOSE_TIMEOUT_MILLIS = 2_000
        const val MAX_REASON = 300
    }
}
