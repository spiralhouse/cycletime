package io.spiralhouse.cycletime.accounts

import io.ktor.http.Url
import io.ktor.client.HttpClient
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import kotlin.time.Duration.Companion.days

private fun io.ktor.client.statement.HttpResponse.sessionCookie(): String? =
    headers.getAll(HttpHeaders.SetCookie)?.firstOrNull { it.startsWith("ct_session=") }

class WebPagesTest : StringSpec({
    "serve names every missing team setting, the public address included" {
        val named = io.spiralhouse.cycletime.missingTeamSettings(emptyMap()).joinToString()
        listOf("CYCLETIME_BASE_URL", "SESSION_SECRET", "GITHUB_CLIENT_ID", "GITHUB_CLIENT_SECRET").forEach {
            named shouldContain it
        }
    }

    lateinit var f: TeamFixture

    beforeEach { f = TeamFixture() }
    afterEach { f.close() }

    "a signed-out browser is sent to sign in and then to the page it asked for" {
        val ann = f.user("ann")
        f.server.accounts.createTeam(ann.id, "Acme")
        f.web {
            val asked = mapOf(
                "/" to "/dashboard",
                "/dashboard" to "/dashboard",
                "/dashboard/projects/p1?filter=a%20b&x=1" to "/dashboard/projects/p1?filter=a%20b&x=1"
            )
            for ((address, landing) in asked) {
                val visitor = browser()
                val turned = visitor.page(address)
                turned.status shouldBe HttpStatusCode.Found
                val signInPage = Url(turned.headers[HttpHeaders.Location]!!)
                signInPage.encodedPath shouldBe "/sign-in"
                signInPage.parameters["return_to"] shouldBe landing
                visitor.signIn(f, "ann", landing).headers[HttpHeaders.Location] shouldBe landing
            }
        }
    }

    "someone signed in who is in no team yet is sent to the account page, not to sign in again" {
        f.web {
            val newcomer = browser()
            newcomer.signIn(f, "cat")
            val turned = newcomer.page("/dashboard")
            turned.status shouldBe HttpStatusCode.Found
            Url(turned.headers[HttpHeaders.Location]!!).encodedPath shouldBe "/account"
        }
    }

    "callers that are not browsers are still answered 401" {
        f.web {
            for (address in listOf("/", "/dashboard", "/dashboard/projects/p1")) {
                browser().get(address).status shouldBe HttpStatusCode.Unauthorized
                browser().get(address) { header(HttpHeaders.Accept, "application/json") }.status shouldBe
                    HttpStatusCode.Unauthorized
            }
            browser().page("/api/probe").status shouldBe HttpStatusCode.Unauthorized
        }
    }

    "sign in, create a team, invite, join, make a token and leave, all through the pages" {
        f.web {
            val ann = browser()
            val signedIn = ann.signIn(f, "ann")
            signedIn.sessionCookie()!!.let {
                it shouldContain "HttpOnly"
                it shouldContain "SameSite=Lax"
            }
            val created = ann.post("/teams", ann.csrf(), "name" to "Acme <Rockets>")
            created.status shouldBe HttpStatusCode.SeeOther
            val teamPath = created.headers[HttpHeaders.Location]!!
            ann.get(teamPath).bodyAsText().let {
                it shouldContain "Acme &lt;Rockets&gt;"
                it shouldNotContain "<Rockets>"
            }

            val invited = ann.post("$teamPath/invitations", ann.csrf(teamPath), "role" to "member").bodyAsText()
            val link = Regex("$BASE(/invite/cti_[A-Za-z0-9_-]+)").find(invited)!!.groupValues[1]

            val bob = browser()
            val redirect = bob.get(link)
            redirect.status shouldBe HttpStatusCode.Found
            redirect.headers[HttpHeaders.Location]!! shouldContain link.encodeURLParameter()
            bob.signIn(f, "bob", link).headers[HttpHeaders.Location] shouldBe link
            bob.get(link).bodyAsText() shouldContain "You are invited to join"
            bob.post(link, bob.csrf(link)).headers[HttpHeaders.Location] shouldBe teamPath

            val tokens = bob.post("$teamPath/tokens", bob.csrf("$teamPath/tokens"), "name" to "ci", "days" to "30")
            val secret = Regex("ctp_[A-Za-z0-9_-]{43}").find(tokens.bodyAsText())!!.value
            tokens.headers[HttpHeaders.CacheControl] shouldBe "no-store"
            bob.get("$teamPath/tokens").bodyAsText() shouldNotContain secret

            val agent = browser()
            suspend fun probe() = agent.get("/api/probe") { header(HttpHeaders.Authorization, "Bearer $secret") }
            probe().status shouldBe HttpStatusCode.OK
            val bobId = f.user("bob").id
            ann.post("$teamPath/members/$bobId/remove", ann.csrf(teamPath)).status shouldBe HttpStatusCode.SeeOther
            probe().status shouldBe HttpStatusCode.Unauthorized
            bob.get(teamPath).status shouldBe HttpStatusCode.NotFound
            bob.get("/api/probe").status shouldBe HttpStatusCode.Unauthorized
        }
    }

    "a session planted before sign-in is never the one signed in" {
        f.web {
            val attacker = browser()
            val planted = attacker.signIn(f, "eve").sessionCookie()!!.substringBefore(';')

            val victim = createClient { followRedirects = false }
            val start = victim.get("/sign-in/github") { header(HttpHeaders.Cookie, planted) }
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=")
            val stateCookie = start.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
            val done = victim.get("/sign-in/callback?code=${f.github.codeFor("ann")}&state=$state") {
                header(HttpHeaders.Cookie, "$planted; $stateCookie")
            }
            done.sessionCookie()!!.substringBefore(';') shouldNotBe planted
            // The planted session is ended, not upgraded.
            victim.get("/account") { header(HttpHeaders.Cookie, planted) }.status shouldBe HttpStatusCode.Found
        }
    }

    "a sign-in started in another browser is refused" {
        f.web {
            val attacker = browser()
            val start = attacker.get("/sign-in/github")
            val state = start.headers[HttpHeaders.Location]!!.substringAfter("state=")
            val victim = browser()
            val response = victim.get("/sign-in/callback?code=${f.github.codeFor("eve")}&state=$state")
            response.status shouldBe HttpStatusCode.BadRequest
            response.sessionCookie() shouldBe null
        }
    }

    "sign-in only ever returns to a page on this server" {
        f.web {
            listOf("https://evil.example/", "//evil.example/", "/\\evil.example", "evil").forEach { bad ->
                browser().signIn(f, "ann", bad).headers[HttpHeaders.Location] shouldBe "/account"
            }
        }
    }

    "forms need their token and their own origin; signing out is a POST" {
        f.web {
            val ann = browser()
            ann.signIn(f, "ann")
            val csrf = ann.csrf()
            ann.post("/teams", "wrong", "name" to "x").status shouldBe HttpStatusCode.Forbidden
            ann.submitWithOrigin("/teams", csrf, "https://evil.example") shouldBe HttpStatusCode.Forbidden
            ann.get("/sign-out").status shouldNotBe HttpStatusCode.SeeOther
            ann.get("/account").status shouldBe HttpStatusCode.OK
            ann.post("/sign-out", csrf).status shouldBe HttpStatusCode.SeeOther
            ann.get("/account").status shouldBe HttpStatusCode.Found
        }
    }

    "signing out everywhere ends the other browser too, and sessions expire" {
        f.web {
            val laptop = browser()
            val phone = browser()
            laptop.signIn(f, "ann")
            phone.signIn(f, "ann")
            laptop.post("/sign-out-everywhere", laptop.csrf())
            phone.get("/account").status shouldBe HttpStatusCode.Found

            phone.signIn(f, "ann")
            phone.get("/account").status shouldBe HttpStatusCode.OK
            f.time.advance(7.days)
            phone.get("/account").status shouldBe HttpStatusCode.Found
        }
    }

    "another team's pages are not found, with real or guessed ids" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Secret plans")
        val (token, _) = f.server.credentials.createToken(ann.id, team.id, "secret token name", 30)
        f.web {
            val eve = browser()
            eve.signIn(f, "eve")
            val csrf = eve.csrf()
            listOf("", "/tokens", "/activity", "/billing").forEach { page ->
                val response = eve.get("/teams/${team.id}$page")
                response.status shouldBe HttpStatusCode.NotFound
                response.bodyAsText() shouldNotContain "Secret plans"
            }
            listOf(
                "/invitations", "/invitations/x/revoke", "/members/${ann.id}/role", "/members/${ann.id}/remove",
                "/tokens", "/tokens/${token.id}/revoke", "/billing/checkout", "/billing/portal"
            ).forEach { action ->
                val response = eve.post(
                    "/teams/${team.id}$action", csrf, "role" to "member", "name" to "x", "days" to "1"
                )
                response.status shouldNotBe HttpStatusCode.OK
                response.status shouldNotBe HttpStatusCode.SeeOther
            }
            f.server.accounts.members(ann.id, team.id).size shouldBe 1
            f.server.credentials.tokens(ann.id, team.id).size shouldBe 1
        }
    }
})

private suspend fun io.ktor.client.HttpClient.submitWithOrigin(path: String, csrf: String, origin: String) =
    submitForm(path, io.ktor.http.parameters { append("csrf", csrf); append("name", "x") }) {
        header(HttpHeaders.Origin, origin)
    }.status

private suspend fun HttpClient.page(address: String) =
    get(address) { header(HttpHeaders.Accept, "text/html,application/xhtml+xml,*/*;q=0.8") }
