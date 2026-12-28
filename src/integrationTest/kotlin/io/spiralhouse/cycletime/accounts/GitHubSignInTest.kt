package io.spiralhouse.cycletime.accounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.spiralhouse.cycletime.accounts.web.GitHubOAuthIdentity
import io.spiralhouse.cycletime.infrastructure.auth.AuthenticationException
import io.spiralhouse.cycletime.infrastructure.config.OAuthConfig
import java.net.ServerSocket

/** The real GitHub client against a local stand-in, alone and inside the team server's sign-in. */
class GitHubSignInTest : StringSpec({
    lateinit var github: GitHubStandIn
    lateinit var client: HttpClient

    beforeEach {
        github = GitHubStandIn()
        client = HttpClient(CIO) { engine { requestTimeout = 1000 } }
    }
    afterEach {
        client.close()
        github.close()
    }

    fun config(at: String = github.url, secret: String = "secret") = OAuthConfig(
        clientId = "id",
        clientSecret = secret,
        callbackUrl = "$BASE/sign-in/callback",
        authorizeUrl = "$at/login/oauth/authorize",
        accessTokenUrl = "$at/login/oauth/access_token",
        userInfoUrl = "$at/user"
    )

    fun identity(config: OAuthConfig = config()) = GitHubOAuthIdentity(config, client)

    suspend fun refused(identity: GitHubOAuthIdentity, code: String): String =
        shouldThrow<AuthenticationException> { identity.identify(code) }.message!!

    "the browser is sent to GitHub asking only to read the profile" {
        val url = Url(identity().authorizeUrl("st&te=1"))

        url.parameters["client_id"] shouldBe "id"
        url.parameters["redirect_uri"] shouldBe "$BASE/sign-in/callback"
        url.parameters["scope"] shouldBe "read:user"
        url.parameters["state"] shouldBe "st&te=1"
        url.parameters["client_secret"] shouldBe null
    }

    "a good code gives the profile, once" {
        val code = github.codeFor("ada")

        val user = identity().identify(code)

        user.login shouldBe "ada"
        user.id shouldBe "ada".hashCode().toLong()
        refused(identity(), code) shouldContain "did not accept"
    }

    "a made-up code or a wrong client secret is refused" {
        refused(identity(), "made-up") shouldContain "did not accept"
        refused(identity(config(secret = "wrong")), github.codeFor("ada")) shouldContain "did not accept"
    }

    "a profile GitHub refuses or garbles signs nobody in" {
        github.fault = GitHubStandIn.Fault.PROFILE_REFUSED
        refused(identity(), github.codeFor("ada")) shouldContain "profile"

        github.fault = GitHubStandIn.Fault.PROFILE_GARBLED
        refused(identity(), github.codeFor("ada")) shouldContain "profile"
    }

    "an error page from GitHub signs nobody in" {
        github.fault = GitHubStandIn.Fault.SERVER_ERROR
        refused(identity(), github.codeFor("ada")) shouldContain "did not accept"
    }

    "GitHub not answering, or not there at all, is a refusal and not a crash" {
        github.fault = GitHubStandIn.Fault.SILENT
        refused(identity(), "code") shouldContain "could not be reached"

        val nobody = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        refused(identity(config(at = nobody)), "code") shouldContain "could not be reached"
    }

    suspend fun HttpClient.startSignIn(): String =
        get("/sign-in/github").headers[HttpHeaders.Location]!!

    /** Lets the stand-in play its part of the redirect, and returns the path it sends the browser back to. */
    suspend fun comeBack(toGitHub: String): String {
        val back = HttpClient(CIO) { followRedirects = false }.use { it.get(toGitHub) }
        return back.headers[HttpHeaders.Location]!!.removePrefix(BASE)
    }

    suspend fun HttpResponse.shouldNotHaveSignedIn(status: HttpStatusCode, said: String) {
        this.status shouldBe status
        bodyAsText() shouldContain said
    }

    "signing in through GitHub opens the account, and the callback cannot be used twice" {
        TeamFixture(identity = identity()).use { team ->
            team.web {
                val browser = browser()

                val callback = comeBack(browser.startSignIn())
                browser.get(callback).status shouldBe HttpStatusCode.Found

                browser.get("/account").bodyAsText() shouldContain "octo"
                browser.get(callback).status shouldBe HttpStatusCode.BadRequest
            }
        }
    }

    "a wrong or missing state signs nobody in, and the code is not even sent to GitHub" {
        TeamFixture(identity = identity()).use { team ->
            team.web {
                val browser = browser()
                browser.startSignIn()
                val code = github.codeFor("mallory")

                listOf("&state=not-the-one", "").forEach { state ->
                    browser.get("/sign-in/callback?code=$code$state")
                        .shouldNotHaveSignedIn(HttpStatusCode.BadRequest, "another browser")
                }

                browser.get("/account").status shouldBe HttpStatusCode.Found
                github.requests.shouldBeEmpty()
            }
        }
    }

    "a link from someone else's sign-in does not work in this browser" {
        TeamFixture(identity = identity()).use { team ->
            team.web {
                val theirs = comeBack(browser().startSignIn())

                browser().get(theirs).shouldNotHaveSignedIn(HttpStatusCode.BadRequest, "another browser")
            }
        }
    }

    "when GitHub fails in the middle, the person is told and is not signed in" {
        TeamFixture(identity = identity()).use { team ->
            team.web {
                val browser = browser()
                val callback = comeBack(browser.startSignIn())
                github.fault = GitHubStandIn.Fault.SILENT

                browser.get(callback)
                    .shouldNotHaveSignedIn(HttpStatusCode.BadGateway, "GitHub did not confirm your sign-in")

                browser.get("/account").status shouldBe HttpStatusCode.Found
            }
        }
    }
})
