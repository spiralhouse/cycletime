package io.spiralhouse.cycletime.integration.http

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.infrastructure.database.DatabaseProvider
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val PATIENCE = 20L

/** The real server on a real connection. */
private class Server(private val directory: Path) {
    private val settings = RuntimeSettings.fromEnvironment(home = DataHome(directory))
    private val context = ServerContext.create(settings)
    lateinit var database: DatabaseProvider
    private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        module(context)
        monitor.subscribe(ApplicationStarted) {
            val provider: DatabaseProvider by it.dependencies
            database = provider
        }
    }.start()
    val port = runBlocking { server.engine.resolvedConnectors().first().port }
    private val token = Files.readString(settings.home.tokenFile).trim()

    fun request(body: String, announced: Int = body.toByteArray().size): Socket = Socket("127.0.0.1", port).apply {
        soTimeout = PATIENCE.toInt() * 1000
        getOutputStream().write(
            ("POST /mcp HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\nConnection: close\r\n" +
                "Content-Type: application/json\r\nAccept: application/json\r\n" +
                "Content-Length: $announced\r\n\r\n$body").toByteArray()
        )
        getOutputStream().flush()
    }

    fun tool(name: String, arguments: String = "{}"): String =
        request(message(name, arguments)).use { it.getInputStream().readBytes().decodeToString() }

    fun message(name: String, arguments: String) =
        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$arguments}}"""

    /** Sends [chunks] as a chunked body, unfinished, and says there is nothing more. */
    fun breakOff(chunks: String = "32\r\n{\"json\"", signedIn: Boolean = true): String = Socket("127.0.0.1", port).use {
        it.soTimeout = PATIENCE.toInt() * 1000
        val authorization = if (signedIn) "Authorization: Bearer $token\r\n" else ""
        it.getOutputStream().write(
            ("POST /mcp HTTP/1.1\r\nHost: localhost\r\n${authorization}Connection: close\r\n" +
                "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n$chunks").toByteArray()
        )
        it.shutdownOutput()
        it.getInputStream().readBytes().decodeToString()
    }

    fun stop() = server.stop(0, 0)
}

class CutMessageAndStopTest : StringSpec({

    "a message cut off before it had fully arrived is not carried out" {
        val directory = Files.createTempDirectory("cycletime-cut")
        val server = Server(directory)
        try {
            // Whole and valid JSON, but less than announced: the sender had not finished.
            val whole = server.message("project_create_project", """{"name":"Sent short"}""")
            val half = server.message("project_create_project", """{"name":"Sent half"}""")
            listOf(whole to whole.length + 10, half.dropLast(15) to half.length).forEach { (sent, announced) ->
                server.request(sent, announced).use {
                    it.shutdownOutput()
                    it.getInputStream().readBytes().decodeToString() shouldContain "400"
                }
                server.request(sent, announced).apply { setSoLinger(true, 0) }.close()
            }

            // The same in chunks: all of the JSON arrives, but the sender never ends the body.
            val chunked = server.message("project_create_project", """{"name":"Sent in chunks"}""")
            val size = chunked.toByteArray().size
            val broken = listOf(
                "${(size + 9).toString(16)}\r\n$chunked",
                "${size.toString(16)}\r\n$chunked",
                "${size.toString(16)}\r\n$chunked\r",
                "${size.toString(16)}\r\n$chunked\r\n0",
                "${size.toString(16)}\r\n$chunked\r\nzz\r\n"
            )
            repeat(20) {
                broken.forEach { server.breakOff(it) shouldContain " 400 " }
            }

            val projects = server.tool("project_list_projects")
            projects shouldContain "200 OK"
            projects shouldNotContain "Sent"
        } finally {
            server.stop()
            directory.toFile().deleteRecursively()
        }
    }

    "a chunked body that breaks off is a bad request, never an error of the server" {
        val directory = Files.createTempDirectory("cycletime-chunk")
        val server = Server(directory)
        val log = ListAppender<ILoggingEvent>().apply { start() }
        (LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger).addAppender(log)
        try {
            // Ktor answers these with a 400 of its own, in a race with ours; many, so that both win.
            repeat(100) {
                server.breakOff() shouldContain " 400 "
            }
            // Refused before the body is read: Ktor may then drop the connection before anything is said.
            repeat(300) {
                server.breakOff(signedIn = false) shouldNotContain " 500 "
            }
        } finally {
            server.stop()
            directory.toFile().deleteRecursively()
        }

        log.list.toList().filter { it.level.isGreaterOrEqual(Level.ERROR) }.map { it.formattedMessage }
            .shouldBeEmpty()
    }

    "stopping the server waits for a call whose caller has gone" {
        val directory = Files.createTempDirectory("cycletime-stop")
        var server = Server(directory)
        val log = ListAppender<ILoggingEvent>().apply { start() }
        (LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger).addAppender(log)
        try {
            val project = server.tool("project_create_project", """{"name":"Held"}""")
            val id = Regex("""[0-9a-f]{8}-[0-9a-f-]{27}""").findAll(project.substringAfter("result")).first().value

            // Holds the project's row, so that adding an issue to it has to wait.
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder = thread {
                transaction(server.database.getDatabase()) {
                    exec("SELECT id FROM projects FOR UPDATE") { while (it.next()) Unit }
                    held.countDown()
                    release.await(PATIENCE, TimeUnit.SECONDS)
                }
            }
            held.await(PATIENCE, TimeUnit.SECONDS).shouldBeTrue()

            val add = server.message("issue_create_issue", """{"project":"$id","title":"Added while stopping"}""")
            val caller = server.request(add)
            // Waiting inside the database for the row held above.
            val waiting = { transaction(server.database.getDatabase()) {
                exec("SELECT COUNT(*) FROM information_schema.sessions WHERE blocker_id IS NOT NULL") {
                    it.next()
                    it.getInt(1)
                }
            } }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE)
            while (waiting() == 0 && System.nanoTime() < deadline) Thread.onSpinWait()
            waiting() shouldBe 1
            caller.setSoLinger(true, 0)
            caller.close()

            val stopper = thread { server.stop() }
            stopper.join(1_000)
            stopper.isAlive.shouldBeTrue()
            release.countDown()
            stopper.join(PATIENCE * 1000)
            holder.join()

            server = Server(directory)
            server.tool("issue_list_issues", """{"project":"$id"}""") shouldContain "Added while stopping"
            // Its answer had nowhere to go, which is nothing to report. (Said by now: a server has started since.)
            log.list.toList().filter { it.level.isGreaterOrEqual(Level.ERROR) }.map { it.formattedMessage }
                .shouldBeEmpty()
        } finally {
            server.stop()
            directory.toFile().deleteRecursively()
        }
    }
})
