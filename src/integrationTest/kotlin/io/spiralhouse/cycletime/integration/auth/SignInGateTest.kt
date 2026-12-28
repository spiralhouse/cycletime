package io.spiralhouse.cycletime.integration.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ServerContext
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.module
import java.nio.file.Files

/** What the running local server tells a caller it does not know, and what it gives them anyway. */
class SignInGateTest : StringSpec({
    "a stranger is told to authenticate, can check health and can sign out of nothing" {
        val directory = Files.createTempDirectory("cycletime-gate")
        val settings = RuntimeSettings.fromEnvironment(home = DataHome(directory))
        testApplication {
            application { module(ServerContext.create(settings)) }
            val client = createClient { followRedirects = false }
            val junk = "cycletime_local=1.2.3"

            val refused = client.get("/api/v1/projects") { header(HttpHeaders.Host, "localhost") }
            refused.status shouldBe HttpStatusCode.Unauthorized
            refused.headers[HttpHeaders.WWWAuthenticate]!! shouldContain "Bearer"
            refused.bodyAsText() shouldContain "\"error\":\"Authentication required\""

            val page = client.get("/dashboard") {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Accept, "text/html")
            }
            page.status shouldBe HttpStatusCode.Found
            page.headers[HttpHeaders.Location] shouldBe "/login"

            listOf(null, junk).forEach { cookie ->
                client.get("/health") {
                    header(HttpHeaders.Host, "localhost")
                    cookie?.let { header(HttpHeaders.Cookie, it) }
                }.status shouldBe HttpStatusCode.OK
            }

            val out = client.post("/auth/logout") { header(HttpHeaders.Host, "localhost") }
            out.status shouldBe HttpStatusCode.Found
            out.headers[HttpHeaders.Location] shouldBe "/login"
        }
        directory.toFile().deleteRecursively()
    }
})
