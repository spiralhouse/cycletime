package io.spiralhouse.cycletime.cli

import io.spiralhouse.cycletime.cli.bridge.LoopbackHttp
import io.spiralhouse.cycletime.cli.bridge.ServerStarter
import io.spiralhouse.cycletime.cli.bridge.encodeHeader
import io.spiralhouse.cycletime.cli.bridge.findWorkspace
import io.spiralhouse.cycletime.domain.services.BuildInfo
import io.spiralhouse.cycletime.infrastructure.auth.LocalSecrets
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.concurrent.thread
import java.util.concurrent.TimeUnit

private const val COMMAND_TIMEOUT_MILLIS = 60_000
private const val CONTEXT_TIMEOUT_MILLIS = 600
private const val CONTEXT_DEADLINE_MILLIS = 800L
private const val STDIN_WAIT_MILLIS = 150L

/**
 * Set by tests only: how long the hook waits, at each step, instead of the limits above. They run
 * on machines too busy to keep those, and test what the hook says, not how soon it gives up.
 */
private const val CONTEXT_PATIENCE_PROPERTY = "cycletime.context.patienceMillis"
private val contextPatience: Long? get() = System.getProperty(CONTEXT_PATIENCE_PROPERTY)?.toLongOrNull()
private const val MAX_HOOK_BYTES = 64 * 1024
private const val CONTEXT_LINE_LIMIT = 400

private fun bearer(home: DataHome): Map<String, String> {
    val token = LocalSecrets.read(home.tokenFile) ?: throw IOException("No access token at ${home.tokenFile}")
    return mapOf("Authorization" to "Bearer $token")
}

fun status(home: DataHome): Int {
    val info = ServerFiles(home).running()
    if (info == null) {
        println("CycleTime is not running. Data folder: $home")
        return EXIT_ERROR
    }
    println("CycleTime ${info.version} is running")
    println("  address:  http://127.0.0.1:${info.port}")
    println("  process:  ${info.pid}")
    println("  since:    ${info.startedAt}")
    println("  data:     $home")
    return 0
}

fun stop(home: DataHome): Int {
    val files = ServerFiles(home)
    val info = files.running()
    if (info == null) {
        println("CycleTime is not running.")
        return if (files.isLocked()) EXIT_ERROR else 0
    }
    if (!stopServer(files, info)) {
        System.err.println("The server (process ${info.pid}) did not stop.")
        return EXIT_ERROR
    }
    println("CycleTime stopped.")
    return 0
}

fun dashboard(home: DataHome, open: Boolean): Int {
    val server = ServerStarter(home, BuildInfo.version) { System.err.println(it) }.ensure()
    val reply = LoopbackHttp.post(server.port, "/api/auth/codes", bearer(home), "", COMMAND_TIMEOUT_MILLIS)
    if (reply.status != 200) {
        System.err.println("The server refused to make a sign-in link (HTTP ${reply.status}).")
        return EXIT_ERROR
    }
    val code = Json.parseToJsonElement(reply.body).jsonObject.getValue("code").jsonPrimitive.content
    val link = "http://127.0.0.1:${server.port}/auth/signin?code=$code"
    println("Open this link within five minutes. It works once:\n$link")
    if (open) openBrowser(link)
    return 0
}

private fun openBrowser(link: String) {
    val opener = if (System.getProperty("os.name").startsWith("Mac")) "open" else "xdg-open"
    runCatching {
        ProcessBuilder(opener, link)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor(2, TimeUnit.SECONDS)
    }
}

/**
 * What the session-start hook prints: at most two short lines about this folder's project.
 *
 * Silence is the answer to every problem. It never writes to stderr, never starts a server,
 * never claims a task, and gives up well inside a second.
 */
fun context(home: DataHome, input: InputStream, out: PrintStream): Int {
    var answer: String? = null
    val work = thread(isDaemon = true) {
        answer = runCatching { projectLines(home, hookDirectory(input)) }.getOrNull()
    }
    work.join(contextPatience ?: CONTEXT_DEADLINE_MILLIS)
    answer?.let(out::println)
    return 0
}

private fun projectLines(home: DataHome, directory: Path?): String? {
    val server = ServerFiles(home).running() ?: return null
    val workspace = findWorkspace(workingDirectory = directory ?: Paths.get(""))
    val headers = bearer(home) + ("X-CycleTime-Workspace" to encodeHeader(workspace))
    val reply = LoopbackHttp.request(
        "GET", server.port, "/api/context", headers, ByteArray(0), contextPatience?.toInt() ?: CONTEXT_TIMEOUT_MILLIS
    )
    if (reply.status != 200) return null
    return reply.body.lines().filter { it.isNotBlank() }.take(2)
        .joinToString("\n") { it.take(CONTEXT_LINE_LIMIT) }
        .takeIf { it.isNotEmpty() }
}

/** The `cwd` in the JSON a hook is given on stdin. Run by hand, there is none. */
private fun hookDirectory(input: InputStream): Path? {
    var cwd: String? = null
    val reader = thread(isDaemon = true) {
        cwd = runCatching {
            val text = input.readNBytes(MAX_HOOK_BYTES).toString(Charsets.UTF_8)
            Json.parseToJsonElement(text).jsonObject.getValue("cwd").jsonPrimitive.content
        }.getOrNull()
    }
    reader.join(contextPatience ?: STDIN_WAIT_MILLIS)
    return cwd?.let(Paths::get)?.takeIf(Files::isDirectory)
}
