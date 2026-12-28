package io.spiralhouse.cycletime.integration.web

import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import io.ktor.http.parametersOf
import io.ktor.server.application.Application
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.browser
import io.spiralhouse.cycletime.accounts.csrf
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.DashboardSignIn
import io.spiralhouse.cycletime.infrastructure.auth.installDashboardSignIn
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.integration.dashboard.inMemoryDatabase
import io.spiralhouse.cycletime.integration.routes
import io.spiralhouse.cycletime.security.securityServer
import io.spiralhouse.cycletime.security.teamDatabase
import io.spiralhouse.cycletime.web.Assets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.DriverManager

private const val CALLBACK = "http://localhost:53117"

/** Where a form may end up besides here, after a redirect: at the payment provider, or back at the agent. */
private val FORMS_MAY_END_AT = mapOf(
    "GET /teams/{teamId}/billing" to setOf("https://checkout.stripe.com", "https://billing.stripe.com"),
    "GET /oauth/authorize" to setOf(CALLBACK)
)

/** More than one address may make to sign in within a minute. */
private const val ATTEMPTS = 40

private val PARAMETER = Regex("""\{(\w+)[^}]*\}""")
private val TAG = Regex("""<([a-zA-Z][\w:-]*)((?:\s+[^\s=>/]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s"'>]+))?)*)\s*/?>""")
private val ATTRIBUTE = Regex("""([^\s=>/]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
private val STYLE_ADDRESS = Regex("""(?:url\(|@import)\s*["']?([^"')\s;]+)""", RegexOption.IGNORE_CASE)

private val SIGN_OUT = setOf("/sign-out", "/sign-out-everywhere", "/auth/logout")

/** Attributes whose address the browser asks by itself or sends a form to. */
private val LOADED = setOf(
    "src", "srcset", "poster", "data", "background", "manifest", "ping", "action", "formaction", "xlink:href",
    "hx-get", "hx-post", "hx-put", "hx-patch", "hx-delete"
)

/** Tags whose `href` only a person follows. */
private val LINKS = setOf("a", "area")

/** Everything markup loads or sends to, that is not an address of ours. */
private fun outside(markup: String): List<String> {
    val named = TAG.findAll(markup).flatMap { tag ->
        val name = tag.groupValues[1].lowercase()
        ATTRIBUTE.findAll(tag.groupValues[2]).mapNotNull { found ->
            val attribute = found.groupValues[1].lowercase()
            val value = found.groupValues.drop(2).joinToString("")
            value.takeIf { attribute in LOADED || attribute == "href" && name !in LINKS }
        }
    }
    val styles = STYLE_ADDRESS.findAll(markup).map { it.groupValues[1] }
    return (named + styles).filterNot(::isOurs).toList()
}

/** Addresses without a scheme and a host. */
private fun isOurs(address: String) = !Regex("""\s*([a-zA-Z][\w+.-]*:|[/\\]{2}).*""").matches(address)

private class Answer(val route: String, val response: HttpResponse, val body: String) {
    val isPage = response.contentType()?.match(ContentType.Text.Html) == true || "<html" in body
}

/** Asks for every route: with addresses of things that exist and that do not, signed in and signed out. */
private class Visit(
    private val application: Application,
    private val existing: Map<String, String>,
    private val csrf: String = "",
    private val stranger: Pair<HttpClient, HttpRequestBuilder.() -> Unit>,
    private val person: HttpClient
) {
    val answers = mutableListOf<Answer>()

    suspend fun everyRoute() {
        // Signing out comes last, or the rest would only meet a stranger.
        val routes = application.routes().filter { it.first == "GET" || it.first == "POST" }
            .sortedBy { (method, path) -> if (path in SIGN_OUT) 2 else if (method == "POST") 1 else 0 }
        for ((method, path) in routes) {
            for (known in listOf(true, false)) {
                val address = PARAMETER.replace(path) { existing[it.groupValues[1]].takeIf { known } ?: "nothing" }
                ask(stranger.first, method, path, address, stranger.second)
                ask(person, method, path, address)
                ask(person, method, path, address) { header("HX-Request", "true") }
            }
        }
    }

    suspend fun ask(
        client: HttpClient = person,
        method: String,
        path: String,
        address: String = path,
        more: HttpRequestBuilder.() -> Unit = {}
    ) {
        val response = client.request(address) {
            this.method = HttpMethod.parse(method)
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,*/*;q=0.8")
            if (method == "POST") {
                header(HttpHeaders.Origin, "http://localhost")
                setBody(FormDataContent(parametersOf("csrf", csrf)))
            }
            more()
        }
        answers += Answer("$method $path", response, response.bodyAsText())
    }

    /** What is refused before any route sees it. */
    suspend fun refusals() {
        ask(method = "GET", path = "/no/such/page")
        ask(method = "POST", path = "/dashboard/settings") { headers[HttpHeaders.Origin] = "https://evil.example" }
        ask(method = "POST", path = "/dashboard/settings") { setBody("x".repeat(2 * 1024 * 1024)) }
        ask(method = "PUT", path = "/dashboard")
    }

    fun check(vararg expected: String) {
        val pages = answers.filter { it.isPage }
        pages.map { "${it.route} ${it.response.status.value}" }.distinct() shouldContainAll expected.toList()
        assertSoftly {
            for (page in pages) withClue("${page.route} ${page.response.status}") {
                outside(page.body) shouldBe emptyList()
                checkPolicy(page)
            }
        }
    }

    private fun checkPolicy(page: Answer) {
        val policies = page.response.headers.getAll("Content-Security-Policy").orEmpty()
        withClue("Content-Security-Policy") { policies.size shouldBe 1 }
        val policy = policies.firstOrNull().orEmpty().split(';').map { it.trim().split(' ') }
            .associate { it.first() to it.drop(1).toSet() }
        for (closed in listOf("default-src", "base-uri", "frame-ancestors")) {
            withClue(closed) { policy[closed] shouldBe setOf("'none'") }
        }
        val forms = FORMS_MAY_END_AT[page.route].orEmpty()
        for ((directive, sources) in policy) {
            val allowed = when (directive) {
                "form-action" -> forms
                "style-src" -> setOf("'unsafe-inline'")
                else -> emptySet()
            }
            withClue(directive) { (sources - allowed - setOf("'self'", "'none'")) shouldBe emptySet() }
        }
        withClue("form-action") { policy["form-action"].orEmpty().contains("'self'") shouldBe true }
    }
}

/** Registers an agent and gives the address at which a person is asked to let it in. */
private suspend fun HttpClient.consentAddress(): String {
    val answer = post("/oauth/register") {
        contentType(ContentType.Application.Json)
        setBody("""{"client_name": "Agent", "redirect_uris": ["$CALLBACK/callback"]}""")
    }.bodyAsText()
    val client = Json.parseToJsonElement(answer).jsonObject["client_id"]!!.jsonPrimitive.content
    return "/oauth/authorize?" + parametersOf(
        "response_type" to listOf("code"), "client_id" to listOf(client), "redirect_uri" to listOf("$CALLBACK/callback"),
        "code_challenge" to listOf("a".repeat(43)), "code_challenge_method" to listOf("S256"), "resource" to listOf("$BASE/mcp")
    ).formUrlEncode()
}

private suspend fun HttpClient.create(address: String, token: String, body: String): String {
    val answer = post(address) { bearerAuth(token); contentType(ContentType.Application.Json); setBody(body) }.bodyAsText()
    return Json.parseToJsonElement(answer).jsonObject["id"]?.jsonPrimitive?.content ?: error(answer)
}

/** Makes every later question for issues fail, as a broken database would. */
private fun breakDatabase(url: String) = DriverManager.getConnection(url).use { connection ->
    connection.createStatement().use { it.execute("ALTER TABLE issues RENAME TO gone") }
}

class ServedPagesTest : StringSpec({

    "the check itself knows an address of someone else" {
        val ours = """<link rel="icon" href="/assets/a.svg"><a href="https://example.com">out</a><form action="/x">"""
        outside(ours) shouldBe emptyList()
        val theirs = listOf(
            """<script src="https://unpkg.com/x.js"></script>""", """<link rel=stylesheet href=//unpkg.com/x.css>""",
            """<img alt="a > b" src='http://example.com/a.png'>""", """<form method="post" action="https://example.com/">""",
            """<button formaction="https://example.com/">""", """<style>@import "https://example.com/x.css"</style>""",
            """<p style="background:url(//example.com/a.png)">""", """<img src="data:image/png;base64,AAAA">"""
        )
        for (markup in theirs) withClue(markup) { outside(markup).size shouldBe 1 }
    }

    "every page of a local server loads only from the server, and says so to the browser" {
        val database = inMemoryDatabase()
        dashboardServer(database) {
            val project = project()
            story(project, "Lay the pipes")
            application.installDashboardSignIn(DashboardSignIn("s".repeat(32), MockTimeProvider(), home.root.resolve("ended")))
            val stranger: HttpRequestBuilder.() -> Unit = { header("X-Signed-Out", "1") }
            val visit = Visit(
                application, mapOf("project" to "ALPHA", "issue" to "ALPHA-1", "id" to "${project.id}"),
                stranger = browser to stranger, person = browser
            )
            visit.everyRoute()
            visit.refusals()
            breakDatabase(database)
            visit.ask(method = "GET", path = "/dashboard/projects/{project}", address = "/dashboard/projects/ALPHA")
            visit.check(
                "GET /login 200", "GET /auth/signin 401", "GET /dashboard 200", "GET /dashboard/settings 200",
                "GET /dashboard/projects/{project} 200", "GET /dashboard/projects/{project} 404",
                "GET /dashboard/projects/{project}/issues 200", "GET /dashboard/projects/{project}/board 200",
                "GET /dashboard/issues/{issue} 200", "POST /dashboard/issues/{issue} 409",
                "GET /dashboard/projects/{project} 500"
            )
        }
    }

    "every page of a team server loads only from the server, and says so to the browser" {
        val database = teamDatabase()
        securityServer(database) {
            val ann = user("ann")
            val red = team.accounts.createTeam(ann.id, "Red")
            val person = app.browser()
            val start = person.get("/sign-in/github")
            val state = Url(start.headers[HttpHeaders.Location]!!).parameters["state"]!!
            person.get("/sign-in/callback?code=${github.codeFor("ann")}&state=$state")
            val agent = token(ann, red)
            val project = client.create("/api/v1/projects", agent, """{"name": "Pipes", "key": "PIPE"}""")
            client.create("/api/v1/projects/$project/issues", agent, """{"title": "Lay the pipes", "type": "STORY"}""")
            val visit = Visit(
                application, mapOf(
                    "teamId" to red.id, "userId" to ann.id, "project" to "PIPE", "issue" to "PIPE-1",
                    "token" to team.accounts.invite(ann.id, red.id, Role.MEMBER).second
                ),
                csrf = person.csrf(), stranger = client to {}, person = person
            )
            visit.ask(method = "GET", path = "/oauth/authorize", address = person.consentAddress())
            visit.everyRoute()
            visit.refusals()
            // A code GitHub does not know, then more attempts than one address has.
            val other = app.browser()
            val another = Url(other.get("/sign-in/github").headers[HttpHeaders.Location]!!).parameters["state"]!!
            repeat(ATTEMPTS) {
                visit.ask(other, "GET", "/sign-in/callback", "/sign-in/callback?code=wrong&state=$another")
            }
            visit.check(
                "GET /sign-in 200", "GET /sign-in/callback 400", "GET /sign-in/callback 502", "GET /sign-in/callback 429",
                "GET /account 200", "GET /teams/{teamId} 200", "GET /teams/{teamId} 404", "GET /teams/{teamId}/tokens 200",
                "GET /teams/{teamId}/activity 200", "GET /teams/{teamId}/billing 200", "GET /invite/{token} 200",
                "GET /oauth/authorize 200", "GET /oauth/authorize 400", "POST /sign-out 403",
                "GET /dashboard 200", "GET /dashboard/projects/{project} 200", "GET /dashboard/projects/{project}/board 200",
                "GET /dashboard/issues/{issue} 200", "GET /dashboard/settings 200"
            )
        }
    }

    "the styles and pictures of the pages load nothing from elsewhere either" {
        for (name in listOf("app.css", "favicon.svg")) {
            withClue(name) { outside(Assets[name]!!.bytes.decodeToString()) shouldBe emptyList() }
        }
    }
})
