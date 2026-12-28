package io.spiralhouse.cycletime.integration.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.DashboardSignIn
import io.spiralhouse.cycletime.infrastructure.auth.TokenAuthenticator
import io.spiralhouse.cycletime.infrastructure.auth.installDashboardSignIn
import kotlinx.datetime.Instant
import java.nio.file.Files
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val SECRET = "a-signing-secret-of-thirty-two-chars"
private val TOKEN = "t".repeat(40)

/** Signing a browser and an agent in to a local server, with the clock in the test's hands. */
class LocalDashboardSignInTest : StringSpec({
    val time = MockTimeProvider(Instant.parse("2027-01-01T00:00:00Z"))
    val ended = Files.createTempDirectory("signin").resolve("signed-out")
    fun signIn(secret: String = SECRET) = DashboardSignIn(secret, time, ended)

    beforeEach {
        time.setTime(Instant.parse("2027-01-01T00:00:00Z"))
        Files.deleteIfExists(ended)
    }

    /** The routes, and two probes that say whom each way of signing in lets through. */
    fun web(signIn: DashboardSignIn, block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) = testApplication {
        application {
            installDashboardSignIn(signIn)
            routing {
                get("/probe/cookie") {
                    call.respondText(signIn.authenticate(call)?.let { "${it.principal.userId} ${it.ambient}" } ?: "no one")
                }
                get("/probe/token") {
                    val who = TokenAuthenticator(TOKEN).authenticate(call)
                    call.respondText(who?.let { "${it.principal.userId} ${it.ambient}" } ?: "no one")
                }
            }
        }
        block(createClient { followRedirects = false })
    }

    suspend fun HttpClient.who(cookie: String?): String =
        get("/probe/cookie") { cookie?.let { header(HttpHeaders.Cookie, it) } }.bodyAsText()

    fun HttpResponse.cookie() = headers[HttpHeaders.SetCookie]!!.substringBefore(';')

    "a code from the token holder signs one browser in, once" {
        web(signIn()) { client ->
            client.post("/api/auth/codes").status shouldBe HttpStatusCode.Forbidden
            val reply = client.post("/api/auth/codes") { header(HttpHeaders.Authorization, "Bearer $TOKEN") }
            val code = reply.bodyAsText().substringAfter(":\"").substringBefore('"')

            val first = client.get("/auth/signin?code=$code")
            first.status shouldBe HttpStatusCode.Found
            first.headers[HttpHeaders.Location] shouldBe "/dashboard"
            first.headers[HttpHeaders.SetCookie]!! shouldContain "HttpOnly"
            first.headers[HttpHeaders.SetCookie]!! shouldContain "SameSite=Strict"
            first.headers[HttpHeaders.SetCookie]!! shouldContain "Path=/"
            first.headers[HttpHeaders.SetCookie]!! shouldContain "Max-Age=${7.days.inWholeSeconds}"
            client.who(first.cookie()) shouldBe "local true"

            val again = client.get("/auth/signin?code=$code")
            again.status shouldBe HttpStatusCode.Unauthorized
            again.headers[HttpHeaders.SetCookie].shouldBeNull()
            client.get("/auth/signin").status shouldBe HttpStatusCode.Unauthorized
        }
    }

    "a code and a cookie both stop working when they are old" {
        val signIn = signIn()
        web(signIn) { client ->
            val late = signIn.newCode()
            time.advance(5.minutes + 1.seconds)
            client.get("/auth/signin?code=$late").status shouldBe HttpStatusCode.Unauthorized

            val cookie = client.get("/auth/signin?code=${signIn.newCode()}").cookie()
            time.advance(7.days)
            client.who(cookie) shouldBe "local true"
            time.advance(1.seconds)
            client.who(cookie) shouldBe "no one"
        }
    }

    "a cookie that was changed, cut short or signed by another server lets nobody in" {
        val signIn = signIn()
        web(signIn) { client ->
            val cookie = client.get("/auth/signin?code=${signIn.newCode()}").cookie()
            val (name, value) = cookie.split('=')
            val (expiry, id, signature) = value.split('.')
            val other = signIn("another-secret-of-thirty-two-characters")

            listOf(
                "$name=${expiry.toLong() + 1}.$id.$signature",
                "$name=$expiry.${id.reversed()}.$signature",
                "$name=$expiry.$id",
                "$name=soon.$id.$signature",
                "$name=${other.redeem(other.newCode())}",
                null
            ).forEach { client.who(it) shouldBe "no one" }
        }
    }

    "signing out holds after a restart, and only this site may ask for it" {
        val signIn = signIn()
        var cookie = ""
        var other = ""
        web(signIn) { client ->
            cookie = client.get("/auth/signin?code=${signIn.newCode()}").cookie()
            other = client.get("/auth/signin?code=${signIn.newCode()}").cookie()

            client.post("/auth/logout") {
                header(HttpHeaders.Cookie, cookie)
                header(HttpHeaders.Origin, "http://localhost:9999")
            }.status shouldBe HttpStatusCode.Forbidden
            client.who(cookie) shouldBe "local true"

            val out = client.post("/auth/logout") { header(HttpHeaders.Cookie, cookie) }
            out.headers[HttpHeaders.SetCookie]!! shouldContain "Max-Age=0"
            client.who(cookie) shouldBe "no one"
        }

        web(signIn()) { client ->
            client.who(cookie) shouldBe "no one"
            client.who(other) shouldNotBe "no one"
        }
    }

    "a list of signed-out sessions that cannot be read stops the server rather than forgetting it" {
        Files.createDirectory(ended)

        shouldThrow<java.io.IOException> { signIn() }

        Files.delete(ended)
    }

    "the access token is accepted only whole, as a bearer token" {
        web(signIn()) { client ->
            suspend fun who(header: String?) =
                client.get("/probe/token") { header?.let { header(HttpHeaders.Authorization, it) } }.bodyAsText()

            who("Bearer $TOKEN") shouldBe "local false"
            who("bearer $TOKEN") shouldBe "local false"
            listOf("Bearer ${TOKEN}x", "Bearer ${TOKEN.drop(1)}", "Basic $TOKEN", TOKEN, "Bearer ", null)
                .forEach { who(it) shouldBe "no one" }
        }
    }

    "a token too short to be safe is refused at start" {
        shouldThrow<IllegalArgumentException> { TokenAuthenticator("short") }
    }
})
