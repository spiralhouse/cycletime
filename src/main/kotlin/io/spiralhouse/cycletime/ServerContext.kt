package io.spiralhouse.cycletime

import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.DashboardSignIn
import io.spiralhouse.cycletime.infrastructure.auth.LocalSecrets
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.TokenAuthenticator
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings

/** What one server instance runs with. */
class ServerContext(
    val settings: RuntimeSettings,
    val security: Security,
    /** Browser sign-in for the local dashboard; team mode has its own. */
    val dashboardSignIn: DashboardSignIn? = null
) {
    companion object {
        /** The production context: every sign-in method real, nothing to switch off. */
        fun create(
            settings: RuntimeSettings,
            timeProvider: TimeProvider = SystemTimeProvider()
        ): ServerContext {
            val security = Security(settings.mode)
            security.allowedHosts = settings.allowedHosts()
            if (settings.mode == RunMode.TEAM) return ServerContext(settings, security)

            val home = settings.home.prepare()
            security.addAuthenticator(TokenAuthenticator(LocalSecrets.token(home)))
            val signIn = DashboardSignIn(
                LocalSecrets.sessionSecret(home), timeProvider, home.root.resolve("signed-out-sessions")
            )
            security.addAuthenticator(signIn)
            return ServerContext(settings, security, signIn)
        }
    }
}

/** What team mode cannot run without, as sentences to show the person starting it. */
fun missingTeamSettings(env: Map<String, String> = System.getenv()): List<String> {
    fun absent(name: String) = env[name].isNullOrBlank()
    return buildList {
        if (absent("CYCLETIME_BASE_URL")) add("CYCLETIME_BASE_URL is not set (the address people use, https://...)")
        if (absent("GITHUB_CLIENT_ID")) add("GITHUB_CLIENT_ID is not set (your GitHub OAuth app's client id)")
        if (absent("GITHUB_CLIENT_SECRET")) add("GITHUB_CLIENT_SECRET is not set (your GitHub OAuth app's secret)")
        val secret = env["SESSION_SECRET"].orEmpty()
        if (secret.length < MIN_SESSION_SECRET) {
            add("SESSION_SECRET must be at least $MIN_SESSION_SECRET random characters")
        }
    }
}

private const val MIN_SESSION_SECRET = 32
