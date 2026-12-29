package io.spiralhouse.cycletime.security

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.coroutines.runBlocking
import java.net.Socket
import java.nio.file.Files
import java.util.UUID

/** Addresses with an escape that cannot be decoded, each carrying something that must not be written down. */
private val UNDECODABLE = listOf(
    "GET /auth/signin?code=$KEY%zz",
    "GET /sign-in/callback?code=$KEY%zz&state=1",
    "GET /oauth/authorize?state=$KEY%",
    "GET /health?$KEY%g1=1",
    "GET /invite/$KEY%zz",
    "GET /dashboard/projects/$KEY%2",
    "GET /api/v1/projects?live=1&filter=$KEY%zz",
    "POST /mcp?$KEY=%%",
    "POST /billing/webhook?x=$KEY%zz",
    "GET /$KEY%zz"
)

/** The whole program on a real engine: the test host decodes the query before any of this code runs. */
class QueryEscapeLogTest : StringSpec({
    for (mode in RunMode.entries) {
        "an address that cannot be decoded is answered 400 and not logged, $mode mode" {
            val home = DataHome(Files.createTempDirectory("escape-home"))
            val url = "jdbc:h2:mem:escape-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
            val defaults = RuntimeSettings.fromEnvironment(home = home)
            val settings = if (mode == RunMode.TEAM) defaults.copy(databaseUrl = url, mode = mode) else defaults
            val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
                if (mode == RunMode.TEAM) {
                    attributes.put(TeamServerFactory) { db, time ->
                        val config = TeamModeConfig("http://localhost", "s".repeat(32), "id", "secret")
                        TeamServer(config, db, time, FakeGitHub())
                    }
                }
                module(ServerContext(settings, Security(mode)))
            }.start()
            val statuses = mutableListOf<String>()

            val log = logged {
                val port = runBlocking { server.engine.resolvedConnectors().first().port }
                for (line in UNDECODABLE) {
                    Socket("127.0.0.1", port).use { socket ->
                        val request = "$line HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(request.toByteArray())
                        statuses += String(socket.getInputStream().readBytes()).lineSequence().first().trim()
                    }
                }
                // The engine logs what fails after the answer is out; stopping waits for the calls to end.
                server.stop(1_000, 5_000)
            }

            statuses shouldBe UNDECODABLE.map { "HTTP/1.1 400 Bad Request" }
            log.filter { SECRET in it }.map { it.take(300) }.shouldBeEmpty()
        }
    }
})
