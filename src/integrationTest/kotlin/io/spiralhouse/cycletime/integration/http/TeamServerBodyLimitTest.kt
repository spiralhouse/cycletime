package io.spiralhouse.cycletime.integration.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import java.nio.file.Files
import java.util.UUID

/** The limit as the whole product wires it. */
class TeamServerBodyLimitTest : StringSpec({

    "anonymousOauthTokenRequestBodyIsNotBounded" {
        testApplication {
            environment {
                config = MapApplicationConfig(
                    "database.url" to
                        "jdbc:h2:mem:big-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                    "database.driver" to "org.h2.Driver"
                )
            }
            application {
                attributes.put(TeamServerFactory) { db, time ->
                    TeamServer(TeamModeConfig(BASE, "s".repeat(32), "id", "secret"), db, time, FakeGitHub())
                }
                val home = Files.createTempDirectory("team-home").toString()
                val environment = mapOf("CYCLETIME_MODE" to "team", "CYCLETIME_HOME" to home)
                module(ServerContext(RuntimeSettings.fromEnvironment(environment), Security(RunMode.TEAM)))
            }
            for (path in listOf("/oauth/token", "/oauth/revoke")) {
                client.post(path) {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("grant_type=refresh_token&pad=" + "a".repeat(20_000_000))
                }.status shouldBe HttpStatusCode.PayloadTooLarge
            }
        }
    }
})
