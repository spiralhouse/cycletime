package io.spiralhouse.cycletime.test.utils

import io.ktor.server.application.Application
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import java.util.UUID

/**
 * The real application with every caller signed in, for tests about something other than
 * sign-in. Uses the database named by the DATABASE_URL system property, else a fresh one in
 * memory.
 */
fun Application.testModule() {
    val settings = RuntimeSettings.fromEnvironment()
    val database = settings.databaseUrl
        ?: "jdbc:h2:mem:app_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val security = Security(RunMode.LOCAL)
    security.addAuthenticator { Authenticated(Principal.local) }
    module(ServerContext(settings.copy(databaseUrl = database), security))
}
