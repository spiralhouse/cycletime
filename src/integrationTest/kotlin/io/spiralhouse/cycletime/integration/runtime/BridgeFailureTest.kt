package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.spiralhouse.cycletime.cli.ServerFiles
import io.spiralhouse.cycletime.cli.ServerInfo
import io.spiralhouse.cycletime.cli.ServerLock
import io.spiralhouse.cycletime.cli.bridge.McpBridge
import io.spiralhouse.cycletime.cli.bridge.ServerStarter
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.writePrivateFile
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread

class BridgeFailureTest : StringSpec({
    "a change that was under way when the server died is reported as unknown and not sent again" {
        val home = DataHome(Files.createTempDirectory("cycletime-fake")).prepare()
        writePrivateFile(home.tokenFile, "s".repeat(64))
        // A stand-in server: it reads each request and hangs up without answering.
        val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val received = Collections.synchronizedList(mutableListOf<String>())
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                runCatching {
                    listener.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        val length = head.first { it.startsWith("Content-Length") }.substringAfter(": ").toInt()
                        val body = CharArray(length)
                        var read = 0
                        while (read < length) read += input.read(body, read, length - read)
                        if (head.first().contains("/mcp")) received.add(String(body))
                    }
                }
            }
        }

        ServerLock.tryAcquire(home)!!.use {
            ServerFiles(home).write(ServerInfo(ProcessHandle.current().pid(), listener.localPort, "1.0.0", "now"))
            val request = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"issue_create_issue"}}"""
            val output = ByteArrayOutputStream()
            McpBridge(
                home, ServerStarter(home, "1.0.0") {}, home.root,
                (request + "\n").byteInputStream(), output
            ) {}.run()

            val reply = output.toString()
            reply shouldContain "\"id\":7"
            reply shouldContain "\"isError\":true"
            reply shouldContain "not known whether"
            received.count { it.contains("issue_create_issue") } shouldBe 1
        }
        listener.close()
        home.root.toFile().deleteRecursively()
    }
})
