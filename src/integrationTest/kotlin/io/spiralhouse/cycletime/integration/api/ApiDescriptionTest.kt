package io.spiralhouse.cycletime.integration.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.spiralhouse.cycletime.infrastructure.auth.security
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.security.securityServer

private const val DESCRIPTION = "/swagger/documentation.yaml"
private val ROUTE = Regex("""(/.*?)/?\(method:([A-Z]+)\)""")
private val PATH = Regex(""" {2}(/\S*):""")
private val METHOD = Regex(""" {4}(get|put|post|delete|options|head|patch|trace):""")

/** Addresses that only say what replaced them. */
private val REMOVED = Regex("/api/(projects|issues|workflows)(/.*)?")

/** Where people sign in and look at pages, and the sign-in of agents, which describes itself. */
private val PAGES = setOf(
    "", "dashboard", "login", "auth", "assets", "favicon.ico", "swagger",
    "sign-in", "sign-out", "sign-out-everywhere", "account", "teams", "invite", "oauth", ".well-known"
)

/** Every address with its method, such as "GET /health", but for pages and what other services report to. */
private fun Application.calls(): Set<String> = plugin(RoutingRoot).getAllRoutes()
    .map { route -> ROUTE.matchEntire("$route")?.destructured ?: error("Cannot read the route $route") }
    .filterNot { (path, method) ->
        path.split('/')[1] in PAGES || REMOVED.matches(path) || security.webhook(path) != null || method == "OPTIONS"
    }
    .mapTo(sortedSetOf()) { (path, method) -> "$method $path" }

/** The same from the text of an OpenAPI description. */
private fun described(text: String): Set<String> {
    val calls = sortedSetOf<String>()
    var path = ""
    for (line in text.substringAfter("\npaths:\n").substringBefore("\ncomponents:\n").lines()) {
        PATH.matchEntire(line)?.let { path = it.groupValues[1] }
        METHOD.matchEntire(line)?.let { calls += "${it.groupValues[1].uppercase()} $path" }
    }
    return calls
}

class ApiDescriptionTest : StringSpec({

    "/swagger describes every call there is, and none that there is not" {
        lateinit var described: Set<String>
        val real = sortedSetOf<String>()
        dashboardServer {
            real += application.calls()
            described = described(browser.get(DESCRIPTION).bodyAsText())
        }
        securityServer { real += application.calls() }

        withClue("Missing in openapi/documentation.yaml") { (real - described) shouldBe emptySet() }
        withClue("No such route") { (described - real) shouldBe emptySet() }
    }

    "on a team server /swagger is for people who are signed in" {
        securityServer {
            val ann = user("ann")
            val token = token(ann, team.accounts.createTeam(ann.id, "Red"))
            for (address in listOf("/swagger", DESCRIPTION)) {
                client.get(address).status shouldBe HttpStatusCode.Unauthorized
                client.get(address) { bearerAuth(token) }.status shouldBe HttpStatusCode.OK
            }
            client.get(DESCRIPTION) { bearerAuth(token) }.bodyAsText() shouldContain "openapi: 3"
        }
    }
})
