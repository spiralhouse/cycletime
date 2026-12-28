package io.spiralhouse.cycletime.integration.runtime

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.plugin
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentOptionalParameterRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentTailcardRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import java.nio.file.Files

/** Every path and method the application serves, with placeholders filled in. */
private fun endpoints(node: RoutingNode, path: String = "", method: HttpMethod? = null): List<Pair<HttpMethod, String>> {
    var here = path
    var verb = method
    when (val selector = node.selector) {
        is PathSegmentConstantRouteSelector -> here += "/${selector.value}"
        is PathSegmentParameterRouteSelector, is PathSegmentOptionalParameterRouteSelector,
        is PathSegmentWildcardRouteSelector, is PathSegmentTailcardRouteSelector -> here += "/x"
        is HttpMethodRouteSelector -> verb = selector.method
    }
    val own = if (node.children.isEmpty()) {
        listOf(HttpMethod.Get, HttpMethod.Post).filter { verb == null || verb == it }
            .ifEmpty { listOf(verb!!) }
            .map { it to here.ifEmpty { "/" } }
    } else {
        emptyList()
    }
    return own + node.children.flatMap { endpoints(it, here, verb) }
}

class EveryRouteNeedsSignInTest : StringSpec({
    /** The only paths that may answer a stranger. A new one has to be added here on purpose. */
    fun isMeantToBePublic(path: String) = path == "/health" || path == "/login" || path.startsWith("/auth/") ||
        // The sign-in page's own styles, scripts and icon: fixed files, the same for everyone.
        path == "/assets/x" || path == "/favicon.ico"

    "no route answers a caller who has not signed in" {
        val directory = Files.createTempDirectory("cycletime-routes")
        val settings = RuntimeSettings.fromEnvironment(home = DataHome(directory))
        testApplication {
            lateinit var all: List<Pair<HttpMethod, String>>
            application {
                module(ServerContext.create(settings))
                all = endpoints(plugin(RoutingRoot))
            }
            startApplication()
            val client = createClient { followRedirects = false }
            all.size shouldBeGreaterThan 20

            val open = (all + (HttpMethod.Get to "/no-such-path")).filterNot { isMeantToBePublic(it.second) }
                .filter { (verb, path) ->
                    listOf(null, "Bearer wrong-token").any { credentials ->
                        val response = client.request(path) {
                            method = verb
                            header(HttpHeaders.Host, "localhost")
                            credentials?.let { header(HttpHeaders.Authorization, it) }
                        }
                        response.status.value != 401
                    }
                }
            open.shouldBeEmpty()

            // A page on another site that has made its own name point at this machine
            client.request("/health") { header(HttpHeaders.Host, "attacker.example") }.status.value shouldBe 403
        }
        directory.toFile().deleteRecursively()
    }
})
