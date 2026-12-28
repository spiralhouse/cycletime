package io.spiralhouse.cycletime.integration

import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes

private val ROUTE = Regex("""(/.*?)/?\(method:([A-Z]+)\)""")

/** The method and the address of every route, such as "GET" to "/teams/{teamId}". */
fun Application.routes(): List<Pair<String, String>> = plugin(RoutingRoot).getAllRoutes().map { route ->
    val (path, method) = ROUTE.matchEntire("$route")?.destructured ?: error("Cannot read the route $route")
    method to path
}
