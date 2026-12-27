package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import io.spiralhouse.cycletime.accounts.oauth.ClientDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private const val CLAUDE = "https://claude.ai/oauth/claude-code-client-metadata"
private const val CALLBACK = "http://localhost:53117/callback"
private const val VERIFIER = "a-code-verifier-that-is-long-enough-for-pkce-0123456789"
private val CHALLENGE = Secrets.base64Url(Secrets.sha256(VERIFIER))
private const val RESOURCE = "$BASE/mcp"

private val claudeDocument = ClientDocument(
    "Claude Code", listOf("http://localhost/callback", "http://127.0.0.1/callback"), 1.hours
)

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
private fun JsonObject.text(key: String) = this[key]!!.jsonPrimitive.content
private fun HttpResponse.location() = headers[HttpHeaders.Location]!!

private fun authorizePath(clientId: String = CLAUDE, vararg overrides: Pair<String, String?>): String {
    val query = mutableMapOf<String, String?>(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to CALLBACK,
        "code_challenge" to CHALLENGE,
        "code_challenge_method" to "S256",
        "state" to "st-1",
        "resource" to RESOURCE,
        "scope" to "mcp"
    )
    query.putAll(overrides)
    return "/oauth/authorize?" + query.entries.filter { it.value != null }
        .joinToString("&") { "${it.key}=${it.value!!.encodeURLParameter()}" }
}

/** Approves the consent page shown at [path] for [teamId]; returns the redirect back to the client. */
private suspend fun HttpClient.approve(path: String, teamId: String, decision: String = "approve"): HttpResponse {
    val consent = get(path).bodyAsText()
    val fields = Regex("<input type=\"hidden\" name=\"([^\"]+)\" value=\"([^\"]*)\"").findAll(consent)
        .associate { it.groupValues[1] to it.groupValues[2].replace("&amp;", "&") }
    return submitForm("/oauth/authorize", parameters {
        fields.forEach { (name, value) -> append(name, value) }
        append("team_id", teamId)
        append("decision", decision)
    })
}

private suspend fun HttpClient.token(vararg fields: Pair<String, String>): HttpResponse =
    submitForm("/oauth/token", parameters { fields.forEach { (name, value) -> append(name, value) } })

private suspend fun HttpClient.exchange(code: String, verifier: String = VERIFIER, redirect: String = CALLBACK) =
    token(
        "grant_type" to "authorization_code", "code" to code, "client_id" to CLAUDE,
        "redirect_uri" to redirect, "code_verifier" to verifier, "resource" to RESOURCE
    )

private suspend fun HttpClient.refresh(token: String) =
    token("grant_type" to "refresh_token", "refresh_token" to token, "client_id" to CLAUDE, "resource" to RESOURCE)

private suspend fun HttpClient.mcp(token: String) =
    get("/mcp") { header(HttpHeaders.Authorization, "Bearer $token") }

class OAuthFlowTest : StringSpec({
    lateinit var f: TeamFixture
    lateinit var ann: User
    lateinit var team: Team

    beforeEach {
        f = TeamFixture(documents = mapOf(CLAUDE to claudeDocument))
        ann = f.user("ann")
        team = f.server.accounts.createTeam(ann.id, "Acme")
    }
    afterEach { f.close() }

    "an unauthenticated MCP call is told where to find the authorization server" {
        f.web {
            val web = browser()
            val refused = web.post("/mcp")
            refused.status shouldBe HttpStatusCode.Unauthorized
            refused.headers[HttpHeaders.WWWAuthenticate] shouldBe
                "Bearer resource_metadata=\"$BASE/.well-known/oauth-protected-resource/mcp\", scope=\"mcp\""

            web.mcp("cta_nonsense").headers[HttpHeaders.WWWAuthenticate]!! shouldContain "error=\"invalid_token\""

            listOf("", "/mcp").forEach { suffix ->
                val resource = web.get("/.well-known/oauth-protected-resource$suffix").json()
                resource.text("resource") shouldBe RESOURCE
                resource["authorization_servers"]!!.jsonArray.single().jsonPrimitive.content shouldBe BASE
            }
            val server = web.get("/.well-known/oauth-authorization-server").json()
            server.text("issuer") shouldBe BASE
            server["code_challenge_methods_supported"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe
                listOf("S256")
            server.text("client_id_metadata_document_supported") shouldBe "true"
            server.text("registration_endpoint") shouldBe "$BASE/oauth/register"
        }
    }

    "browser sign-in: consent, code, tokens, a call, rotation, and reuse ends everything" {
        f.web {
            val web = browser()
            // Not signed in: sent to sign in and back to the same request.
            val first = web.get(authorizePath())
            first.status shouldBe HttpStatusCode.Found
            first.location() shouldStartWith "$BASE/sign-in?return_to="
            val returnTo = Url(first.location()).parameters["return_to"]!!
            web.signIn(f, "ann", returnTo).location() shouldBe returnTo

            val consent = web.get(returnTo)
            consent.bodyAsText().let {
                it shouldContain "Claude Code"
                it shouldContain "Acme"
                it shouldContain "Identity published by claude.ai"
                it shouldContain "localhost:53117"
            }
            consent.headers["Content-Security-Policy"]!! shouldContain "form-action 'self' http://localhost:53117"
            consent.headers["X-Frame-Options"] shouldBe "DENY"

            val back = web.approve(returnTo, team.id)
            back.status shouldBe HttpStatusCode.SeeOther
            val redirect = Url(back.location())
            back.location() shouldStartWith "$CALLBACK?"
            redirect.parameters["state"] shouldBe "st-1"
            redirect.parameters["iss"] shouldBe BASE

            val issued = web.exchange(redirect.parameters["code"]!!)
            issued.status shouldBe HttpStatusCode.OK
            issued.headers[HttpHeaders.CacheControl] shouldBe "no-store"
            val tokens = issued.json()
            tokens.text("token_type") shouldBe "Bearer"
            val agent = browser()
            agent.mcp(tokens.text("access_token")).bodyAsText() shouldBe "${ann.id} [${team.id}]"
            // A refresh token is not an access token.
            agent.mcp(tokens.text("refresh_token")).status shouldBe HttpStatusCode.Unauthorized

            f.time.advance(1.hours)
            agent.mcp(tokens.text("access_token")).status shouldBe HttpStatusCode.Unauthorized

            val second = agent.refresh(tokens.text("refresh_token")).json()
            second.text("refresh_token") shouldNotBe tokens.text("refresh_token")
            agent.mcp(second.text("access_token")).status shouldBe HttpStatusCode.OK

            // Someone replays the rotated token: the whole sign-in ends.
            agent.refresh(tokens.text("refresh_token")).json().text("error") shouldBe "invalid_grant"
            agent.mcp(second.text("access_token")).status shouldBe HttpStatusCode.Unauthorized
            agent.refresh(second.text("refresh_token")).status shouldBe HttpStatusCode.BadRequest
        }
    }

    "a code works once, with its own verifier and address, for two minutes" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            suspend fun code() = Url(web.approve(authorizePath(), team.id).location()).parameters["code"]!!

            web.exchange(code(), verifier = "b".repeat(64)).json().text("error") shouldBe "invalid_grant"
            web.exchange(code(), redirect = "http://localhost:1/callback").status shouldBe HttpStatusCode.BadRequest

            val used = code()
            val tokens = web.exchange(used).json()
            web.exchange(used).json().text("error") shouldBe "invalid_grant"
            // Replaying a code also ends what was issued for it.
            web.mcp(tokens.text("access_token")).status shouldBe HttpStatusCode.Unauthorized

            val late = code()
            f.time.advance(2.minutes)
            web.exchange(late).status shouldBe HttpStatusCode.BadRequest
        }
    }

    "nothing is ever redirected to an address the client did not register" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            listOf(
                "https://evil.example/callback",
                "http://localhost.evil.example/callback",
                "http://localhost:53117/other",
                "http://localhost:53117/callback?x=1",
                "http://user@localhost:53117/callback",
                "http://localhost:53117/callback#f"
            ).forEach { bad ->
                val response = web.get(authorizePath(overrides = arrayOf("redirect_uri" to bad)))
                response.status shouldBe HttpStatusCode.BadRequest
                response.headers[HttpHeaders.Location] shouldBe null
            }
            val unknown = web.get(authorizePath(clientId = "ctc-unknown"))
            unknown.status shouldBe HttpStatusCode.BadRequest
            // Any port on the loopback address is fine.
            web.get(authorizePath(overrides = arrayOf("redirect_uri" to "http://127.0.0.1:9/callback"))).status shouldBe
                HttpStatusCode.OK
        }
    }

    "PKCE S256, the code response type and this server's resource are required" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            suspend fun error(vararg overrides: Pair<String, String?>): String {
                val response = web.get(authorizePath(overrides = overrides))
                response.status shouldBe HttpStatusCode.SeeOther
                return Url(response.location()).parameters["error"]!!
            }
            error("code_challenge" to null) shouldBe "invalid_request"
            error("code_challenge_method" to "plain") shouldBe "invalid_request"
            error("code_challenge_method" to null) shouldBe "invalid_request"
            error("response_type" to "token") shouldBe "unsupported_response_type"
            error("resource" to "https://other.example/mcp") shouldBe "invalid_target"
            web.token(
                "grant_type" to "authorization_code", "code" to "x", "client_id" to CLAUDE,
                "redirect_uri" to CALLBACK, "code_verifier" to VERIFIER, "resource" to "https://other.example/mcp"
            ).json().text("error") shouldBe "invalid_target"
            web.token("grant_type" to "password").json().text("error") shouldBe "unsupported_grant_type"
        }
    }

    "denying sends the client an error and no code; a forged consent post is refused" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            val denied = Url(web.approve(authorizePath(), team.id, "deny").location())
            denied.parameters["error"] shouldBe "access_denied"
            denied.parameters["code"] shouldBe null

            // A cross-site form cannot know the CSRF token.
            val forged = web.submitForm("/oauth/authorize", parameters {
                append("response_type", "code")
                append("client_id", CLAUDE)
                append("redirect_uri", CALLBACK)
                append("code_challenge", CHALLENGE)
                append("code_challenge_method", "S256")
                append("team_id", team.id)
                append("decision", "approve")
                append("csrf", "0".repeat(64))
            })
            forged.status shouldBe HttpStatusCode.Forbidden
            forged.headers[HttpHeaders.Location] shouldBe null
        }
    }

    "consent cannot be given for someone else's team" {
        val eve = f.user("eve")
        val other = f.server.accounts.createTeam(eve.id, "Other")
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            val response = web.approve(authorizePath(), other.id)
            response.status shouldBe HttpStatusCode.NotFound
            response.headers[HttpHeaders.Location] shouldBe null
        }
    }

    "a removed member's access and refresh tokens stop at once" {
        val bob = f.join(team, ann, "bob")
        f.web {
            val web = browser()
            web.signIn(f, "bob")
            val code = Url(web.approve(authorizePath(), team.id).location()).parameters["code"]!!
            val tokens = web.exchange(code).json()
            val agent = browser()
            agent.mcp(tokens.text("access_token")).status shouldBe HttpStatusCode.OK
            f.server.accounts.removeMember(ann.id, team.id, bob.id)
            agent.mcp(tokens.text("access_token")).status shouldBe HttpStatusCode.Unauthorized
            agent.refresh(tokens.text("refresh_token")).status shouldBe HttpStatusCode.BadRequest
        }
    }

    "sign out everywhere ends agent sign-ins, and revocation ends one" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            suspend fun tokens() = web.exchange(
                Url(web.approve(authorizePath(), team.id).location()).parameters["code"]!!
            ).json()
            val one = tokens()
            val two = tokens()
            val agent = browser()

            agent.submitForm("/oauth/revoke", parameters {
                append("token", one.text("refresh_token"))
                append("client_id", "someone-else")
            }).status shouldBe HttpStatusCode.OK
            agent.mcp(one.text("access_token")).status shouldBe HttpStatusCode.OK
            agent.submitForm("/oauth/revoke", parameters {
                append("token", one.text("refresh_token"))
                append("client_id", CLAUDE)
            })
            agent.mcp(one.text("access_token")).status shouldBe HttpStatusCode.Unauthorized
            agent.mcp(two.text("access_token")).status shouldBe HttpStatusCode.OK

            web.post("/sign-out-everywhere", web.csrf())
            agent.mcp(two.text("access_token")).status shouldBe HttpStatusCode.Unauthorized
            agent.refresh(two.text("refresh_token")).status shouldBe HttpStatusCode.BadRequest
        }
    }

    "a refresh token expires after thirty idle days" {
        f.web {
            val web = browser()
            web.signIn(f, "ann")
            val code = Url(web.approve(authorizePath(), team.id).location()).parameters["code"]!!
            val tokens = web.exchange(code).json()
            f.time.advance(30.days)
            web.refresh(tokens.text("refresh_token")).status shouldBe HttpStatusCode.BadRequest
        }
    }

    "dynamic registration accepts only https and loopback addresses, and the client can sign in" {
        f.web {
            val web = browser()
            suspend fun register(body: String) = web.post("/oauth/register") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            listOf(
                """{"redirect_uris":["http://evil.example/cb"]}""",
                """{"redirect_uris":["myapp://cb"]}""",
                """{"redirect_uris":[]}""",
                """{}"""
            ).forEach { register(it).json().text("error") shouldBe "invalid_redirect_uri" }
            register("not json").status shouldBe HttpStatusCode.BadRequest

            val created = register(
                """{"client_name":"<script>x</script>","redirect_uris":["http://localhost:4000/cb"],
                    "token_endpoint_auth_method":"client_secret_basic"}"""
            )
            created.status shouldBe HttpStatusCode.Created
            val client = created.json()
            client.text("token_endpoint_auth_method") shouldBe "none"
            client.containsKey("client_secret") shouldBe false

            web.signIn(f, "ann")
            val path = authorizePath(
                client.text("client_id"), "redirect_uri" to "http://localhost:4001/cb"
            )
            web.get(path).bodyAsText().let {
                it shouldNotContain "<script>"
                it shouldContain "has not verified it"
            }
            Url(web.approve(path, team.id).location()).parameters["code"] shouldNotBe null
        }
    }

    "a signed-in stranger sees nothing and cannot make the server fetch documents" {
        TeamFixture(teamCreators = setOf("ann")).use { closed ->
            closed.web {
                val web = browser()
                web.signIn(closed, "mallory")
                web.get("/account").bodyAsText() shouldNotContain "Create a team"
                web.get(authorizePath()).status shouldBe HttpStatusCode.Forbidden
                web.get("/api/probe").status shouldBe HttpStatusCode.Unauthorized
                web.post("/teams", web.csrf(), "name" to "Mine").status shouldBe HttpStatusCode.Forbidden
            }
        }
    }

    "token and registration endpoints are rate limited per address" {
        f.web {
            val web = browser()
            val statuses = (1..121).map { web.token("grant_type" to "refresh_token").status }
            statuses.last() shouldBe HttpStatusCode.TooManyRequests
            statuses.first() shouldBe HttpStatusCode.BadRequest
            f.time.advance(1.minutes)
            web.token("grant_type" to "refresh_token").status shouldBe HttpStatusCode.BadRequest

            val registrations = (1..11).map {
                web.post("/oauth/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"redirect_uris":["http://localhost/cb-${UUID.randomUUID()}"]}""")
                }.status
            }
            registrations.last() shouldBe HttpStatusCode.TooManyRequests
        }
    }
})

