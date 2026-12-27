package io.spiralhouse.cycletime.infrastructure.auth

import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import io.spiralhouse.cycletime.accounts.TeamServer
import io.spiralhouse.cycletime.accounts.web.GitHubOAuthIdentity
import io.spiralhouse.cycletime.billing.StripeSettings
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.config.OAuthConfig
import org.jetbrains.exposed.sql.Database

/**
 * Everything that exists only in team mode: ways to sign in, their routes, public paths
 * (`security.allowPublicPrefix("/.well-known/")`) and the 401 `security.challenge`.
 * Not called in local mode. A missing setting stops the server here; there are no fallbacks.
 */
fun Application.installTeamMode(security: Security) {
    val database: Database by dependencies
    val time: TimeProvider by dependencies
    val factory = attributes.getOrNull(TeamServerFactory) ?: ::fromEnvironment
    val server = factory(database, time)
    server.secure(security)
    routing { server.routes(this) }
}

/** Lets tests run the whole server with a stand-in GitHub and Stripe. Never set in the program itself. */
val TeamServerFactory = AttributeKey<(Database, TimeProvider) -> TeamServer>("cycletime.team-server")

private fun fromEnvironment(database: Database, time: TimeProvider): TeamServer {
    check(TENANCY_VERIFIED) { "Team mode is not available yet: team separation has not been verified" }
    val config = TeamModeConfig.fromEnvironment(System::getenv)
    val stripe = StripeSettings.fromEnvironment(System::getenv)
    val identity = GitHubOAuthIdentity(
        OAuthConfig(config.githubClientId, config.githubClientSecret, "${config.baseUrl}/sign-in/callback")
    )
    return TeamServer(config, database, time, identity, stripe)
}

private const val TENANCY_VERIFIED = false
