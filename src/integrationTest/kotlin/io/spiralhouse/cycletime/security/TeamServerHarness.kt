package io.spiralhouse.cycletime.security

import io.ktor.server.application.Application
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.FakeGitHub
import io.spiralhouse.cycletime.accounts.Team
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.accounts.User
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TeamServerFactory
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import kotlinx.datetime.Instant
import java.nio.file.Files
import java.util.UUID

/** The whole product in team mode, as [module] wires it; only GitHub and the clock are stand-ins. */
class SecurityServer(val app: ApplicationTestBuilder) {
    lateinit var team: TeamServer
    lateinit var application: Application
    val time = MockTimeProvider(Instant.parse("2027-01-01T00:00:00Z"))
    val github = FakeGitHub()
    val client = app.createClient { followRedirects = false }

    suspend fun user(login: String): User = team.accounts.signIn(GitHubUser(login.hashCode().toLong(), login))

    /** An agent token, which is limited to [target]. */
    suspend fun token(user: User, target: Team): String =
        team.credentials.createToken(user.id, target.id, "agent", 1).second
}

fun teamDatabase() =
    "jdbc:h2:mem:sec-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

/**
 * Starting twice on the same [database] is a restart. Without [cleanUpAtStart] nothing is purged but
 * what the test purges, whatever its age.
 */
fun securityServer(
    database: String = teamDatabase(),
    cleanUpAtStart: Boolean = true,
    test: suspend SecurityServer.() -> Unit
) = testApplication {
    val server = SecurityServer(this)
    environment {
        config = MapApplicationConfig(
            "database.url" to database,
            "database.driver" to "org.h2.Driver",
            "retention.enableAutoPurge" to "$cleanUpAtStart"
        )
    }
    application {
        server.application = this
        attributes.put(TeamServerFactory) { db, _ ->
            val config = TeamModeConfig(BASE, "s".repeat(32), "id", "secret", teamCreators = setOf("*"))
            TeamServer(config, db, server.time, server.github).also { server.team = it }
        }
        val home = Files.createTempDirectory("team-home").toString()
        val settings = RuntimeSettings.fromEnvironment(mapOf("CYCLETIME_MODE" to "team", "CYCLETIME_HOME" to home))
        module(ServerContext(settings, Security(RunMode.TEAM)))
    }
    startApplication()
    server.test()
}
