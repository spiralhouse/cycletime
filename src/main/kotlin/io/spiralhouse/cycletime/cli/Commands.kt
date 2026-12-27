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
import java.util.concurrent.TimeUnit

private const val COMMAND_TIMEOUT_MILLIS = 60_000
private const val CONTEXT_TIMEOUT_MILLIS = 1_500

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
 * One line about this folder's project, for a session-start hook. It never fails, never writes
 * to stderr, never starts a server and never claims a task.
 */
fun context(home: DataHome): Int {
    runCatching {
        val server = ServerFiles(home).running() ?: return 0
        val headers = bearer(home) + ("X-CycleTime-Workspace" to encodeHeader(findWorkspace()))
        val reply = LoopbackHttp.request(
            "GET", server.port, "/api/context", headers, ByteArray(0), CONTEXT_TIMEOUT_MILLIS
        )
        if (reply.status == 200) println(reply.body.lineSequence().first())
    }
    return 0
}
