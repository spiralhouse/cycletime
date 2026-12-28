package io.spiralhouse.cycletime.infrastructure.http

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull

/**
 * A POST route that another service calls, proving itself by a signature over the body instead of
 * signing in. Declaring it here is all it takes: the path is open, and its bodies have an allowance
 * of their own, which uploads elsewhere cannot use up.
 *
 * [looksSigned] sees only the headers. It refuses, before a byte of the body is read, a request that
 * cannot be genuine; [handler] still has to verify the signature.
 */
fun Route.webhook(
    path: String,
    looksSigned: (ApplicationCall) -> Boolean,
    handler: suspend RoutingContext.() -> Unit
): Route = post(path) { handler() }.also { application.securityOrNull?.addWebhook(it.toString(), looksSigned) }
