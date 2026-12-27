package io.spiralhouse.cycletime.infrastructure.auth

import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.routing.routing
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
    check(TENANCY_VERIFIED) { "Team mode is not available yet: team separation has not been verified" }
    val config = TeamModeConfig.fromEnvironment(System::getenv)
    val stripe = StripeSettings.fromEnvironment(System::getenv)
    val database: Database by dependencies
    val time: TimeProvider by dependencies
    val identity = GitHubOAuthIdentity(
        OAuthConfig(config.githubClientId, config.githubClientSecret, "${config.baseUrl}/sign-in/callback")
    )
    val server = TeamServer(config, database, time, identity, stripe)
    server.secure(security)
    routing { server.routes(this) }
}

private const val TENANCY_VERIFIED = false
