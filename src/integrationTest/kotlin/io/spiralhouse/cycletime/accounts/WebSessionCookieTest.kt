package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.accounts.web.WebAuth
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser

/** A team server's session cookie, whose flags depend on whether it is served over HTTPS. */
class WebSessionCookieTest : StringSpec({
    suspend fun sessionCookie(fixture: TeamFixture, baseUrl: String): String {
        val user = fixture.server.accounts.signIn(GitHubUser(1, "ada"))
        val auth = WebAuth(
            TeamModeConfig(baseUrl, "s".repeat(32), "id", "secret", setOf("*")),
            fixture.server.credentials
        )
        var header = ""
        testApplication {
            routing {
                get("/in") {
                    auth.signedIn(call, user)
                    call.respondText("ok")
                }
            }
            header = client.get("/in").headers[HttpHeaders.SetCookie]!!
        }
        return header
    }

    "a session cookie the server never issued signs nobody in" {
        TeamFixture().use { fixture ->
            fixture.web {
                val account = client.config { followRedirects = false }.get("/account") {
                    header(HttpHeaders.Cookie, "ct_session=made-up")
                }
                account.status shouldBe HttpStatusCode.Found
            }
        }
    }

    "over HTTPS the cookie is Secure, bound to this host, and ends with the session" {
        TeamFixture().use { fixture ->
            val cookie = sessionCookie(fixture, "https://cycletime.example")

            cookie shouldContain "__Host-ct_session="
            cookie shouldContain "Secure"
            cookie shouldContain "HttpOnly"
            cookie shouldContain "SameSite=Lax"
            cookie shouldContain "Path=/"
            cookie shouldContain "Max-Age=${CredentialService.SESSION_TTL.inWholeSeconds}"
        }
    }

    "over plain HTTP it cannot be Secure, or the browser would never send it back" {
        TeamFixture().use { fixture ->
            sessionCookie(fixture, "http://localhost") shouldNotContain "Secure"
        }
    }
})
