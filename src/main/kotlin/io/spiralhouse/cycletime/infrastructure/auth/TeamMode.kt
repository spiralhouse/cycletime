package io.spiralhouse.cycletime.infrastructure.auth

import io.ktor.server.application.Application

/**
 * Everything that exists only in team mode: ways to sign in (`security.addAuthenticator`), their
 * routes, public paths (`security.allowPublicPrefix("/.well-known/")`) and the 401
 * `security.challenge`. Not called in local mode. The accounts feature owns the body.
 *
 * Until it adds a way to sign in, a team server refuses every request except `/health`.
 */
fun Application.installTeamMode(security: Security) {
}
