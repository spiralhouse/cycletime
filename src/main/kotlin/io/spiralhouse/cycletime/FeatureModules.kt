package io.spiralhouse.cycletime

import io.ktor.server.application.Application

/**
 * Where a feature package plugs into the running server: one line each.
 *
 * Called after dependency injection and security are set up, in both modes. A feature may add
 * routes, open public paths with `security.allowPublicPrefix`, and start background work with
 * `launch` (cancelled when the server stops) or `monitor.subscribe(ApplicationStopping)`.
 */
fun Application.installFeatures() {
}
