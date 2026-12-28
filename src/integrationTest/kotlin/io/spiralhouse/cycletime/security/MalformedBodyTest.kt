package io.spiralhouse.cycletime.security

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.api.middleware.ErrorHandler
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.integration.dashboard.DashboardServer
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.web.getPage
import kotlinx.serialization.SerializationException

private suspend fun DashboardServer.send(path: String, body: TextContent) = browser.post(path) {
    header(HttpHeaders.Host, "localhost")
    header(HttpHeaders.Origin, "http://localhost")
    setBody(body)
}

class MalformedBodyTest : StringSpec({

    val pages = listOf("/dashboard/settings")
    val json = listOf("/api/v1/settings", "/api/v1/settings/validate", "/api/v1/projects")

    "malformed forms on the settings pages are refused, and nothing of them is repeated or logged" {
        dashboardServer {
            for (path in pages) shouldRefuse(path, MALFORMED_FORMS + MALFORMED_JSON) { send(path, it) }
        }
    }

    "malformed JSON is refused, and nothing of it is repeated or logged" {
        dashboardServer {
            for (path in json) shouldRefuse(path, MALFORMED_JSON) { send(path, it) }
        }
    }

    "the same holds for sign-in, accounts and settings on a team server" {
        securityServer {
            val ann = user("ann")
            val home = team.accounts.createTeam(ann.id, "Red")
            val red = home.id
            val session = team.credentials.startSession(ann.id)
            val accounts = listOf(
                "/sign-out", "/sign-out-everywhere", "/teams", "/teams/$red/invitations",
                "/teams/$red/invitations/x/revoke", "/teams/$red/members/x/role", "/teams/$red/members/x/remove",
                "/teams/$red/tokens", "/teams/$red/tokens/x/revoke", "/invite/x",
                "/oauth/authorize", "/oauth/token", "/oauth/revoke"
            )
            val token = token(ann, home)
            suspend fun post(path: String, body: TextContent) = client.post(path) {
                header(HttpHeaders.Cookie, "ct_session=$session")
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, BASE)
                setBody(body)
            }
            shouldRefuse("/mcp", MALFORMED_JSON) { body ->
                client.post("/mcp") { header(HttpHeaders.Authorization, "Bearer $token"); setBody(body) }
            }
            for (path in accounts + pages) shouldRefuse(path, MALFORMED_FORMS) { post(path, it) }
            shouldRefuse("/api/v1/settings", MALFORMED_JSON) { post("/api/v1/settings", it) }
            val registrations = MALFORMED_JSON + ("JSON nested too deeply" to nested(15_000)) // the limit is 16 KB
            shouldRefuse("/oauth/register", registrations) { post("/oauth/register", it) }
        }
    }

    "a failure whose message quotes the request reaches neither the answer nor the log" {
        val parser = SerializationException("Unexpected token in $KEY")
        val failures = mapOf(
            "a parser" to (parser to HttpStatusCode.BadRequest),
            "a conversion" to (BadRequestException("Cannot convert $KEY", parser) to HttpStatusCode.BadRequest),
            "anything else" to (IllegalStateException("Failed at $KEY", parser) to HttpStatusCode.InternalServerError)
        )
        testApplication {
            application {
                install(ContentNegotiation) { json() }
                ErrorHandler.install(this, SystemTimeProvider())
                routing {
                    failures.values.forEachIndexed { at, (failure, _) ->
                        get("/rest/$at") { throw failure }
                        getPage("/page/$at") { throw failure }
                    }
                }
            }
            failures.entries.forEachIndexed { at, (what, expected) ->
                for (kind in listOf("rest", "page")) withClue("$what, $kind") {
                    val log = logged {
                        val response = client.get("/$kind/$at?code=$KEY")
                        if (kind == "rest") response.status shouldBe expected.second
                        response.bodyAsText() shouldNotContain SECRET
                    }
                    log.filter { SECRET in it }.shouldBeEmpty()
                    if (expected.second == HttpStatusCode.InternalServerError) {
                        log.count { it.startsWith("ERROR") && "IllegalStateException" in it } shouldBe 1
                    }
                }
            }
        }
    }
})
