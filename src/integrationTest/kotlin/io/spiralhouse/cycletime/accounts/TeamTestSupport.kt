package io.spiralhouse.cycletime.accounts

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.parameters
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.accounts.oauth.ClientDocument
import io.spiralhouse.cycletime.accounts.oauth.ClientMetadataFetcher
import io.spiralhouse.cycletime.accounts.web.GitHubIdentity
import io.spiralhouse.cycletime.billing.FakeStripe
import io.spiralhouse.cycletime.billing.StripeClient
import io.spiralhouse.cycletime.billing.StripeSettings
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.AuthenticationException
import io.spiralhouse.cycletime.infrastructure.auth.GitHubUser
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.database.MigrationRunner
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.util.UUID
import kotlin.time.Duration.Companion.hours

/** GitHub as far as sign-in needs it. Lives in test code only: the server has no fake identity. */
class FakeGitHub : GitHubIdentity {
    private val codes = mutableMapOf<String, GitHubUser>()

    override fun authorizeUrl(state: String) = "https://github.example/login/oauth/authorize?state=$state"

    fun codeFor(login: String): String {
        val code = UUID.randomUUID().toString()
        codes[code] = GitHubUser(
            id = login.hashCode().toLong(), login = login, name = "Name of $login",
            avatarUrl = "https://avatars.githubusercontent.com/u/1"
        )
        return code
    }

    override suspend fun identify(code: String): GitHubUser =
        codes.remove(code) ?: throw AuthenticationException("unknown code")
}

const val BASE = "http://localhost"

/** A team server on a fresh in-memory database, with a controllable clock. */
class TeamFixture(
    teamCreators: Set<String> = setOf("*"),
    val stripe: FakeStripe? = null,
    documents: Map<String, ClientDocument> = emptyMap(),
    /** Replaces [github], for tests of the real GitHub client. */
    identity: GitHubIdentity? = null,
    gate: WorkGate? = null
) : AutoCloseable {
    val time = MockTimeProvider(Instant.parse("2027-01-01T00:00:00Z"))
    val github = FakeGitHub()
    val config = TeamModeConfig(
        baseUrl = BASE,
        sessionSecret = "s".repeat(32),
        githubClientId = "id",
        githubClientSecret = "secret",
        teamCreators = teamCreators
    )
    val database: Database = Database.connect(
        "jdbc:h2:mem:team-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        driver = "org.h2.Driver"
    )
    val server: TeamServer

    init {
        MigrationRunner(database).migrate()
        val settings = stripe?.let { StripeSettings("sk_test_fake", FakeStripe.WEBHOOK_SECRET) }
        server = TeamServer(
            config, database, time, identity ?: github,
            stripe = settings,
            stripeClient = stripe?.let { StripeClient("sk_test_fake", it.url) },
            fetcher = ClientMetadataFetcher { documents[it] },
            gate = gate ?: WorkGate(config.concurrentRequests)
        )
    }

    suspend fun user(login: String): User =
        server.accounts.signIn(GitHubUser(id = login.hashCode().toLong(), login = login))

    suspend fun join(team: Team, owner: User, login: String, role: Role = Role.MEMBER): User {
        val user = user(login)
        val (_, token) = server.accounts.invite(owner.id, team.id, role)
        server.accounts.acceptInvitation(user.id, token)
        return user
    }

    fun web(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            val security = Security(RunMode.TEAM)
            installSecurity(security)
            server.secure(security)
            routing {
                server.routes(this)
                // Stand-ins for gated product routes: they show who the gate let through.
                listOf("/mcp", "/api/probe").forEach { path ->
                    get(path) { call.respondText(call.signedIn!!.let { "${it.userId} ${it.teamIds}" }) }
                    post(path) { call.respondText(call.signedIn!!.let { "${it.userId} ${it.teamIds}" }) }
                }
            }
        }
        block()
    }

    override fun close() {
        TransactionManager.closeAndUnregister(database)
    }
}

/** A browser: keeps cookies and does not follow redirects, so each step can be checked. */
fun ApplicationTestBuilder.browser(): HttpClient = createClient {
    install(HttpCookies) { storage = AcceptAllCookiesStorage() }
    followRedirects = false
}

suspend fun HttpClient.signIn(fixture: TeamFixture, login: String, returnTo: String = "/account"): HttpResponse {
    val start = get("/sign-in/github") { url.parameters.append("return_to", returnTo) }
    val state = Url(start.headers[HttpHeaders.Location]!!).parameters["state"]!!
    return get("/sign-in/callback?code=${fixture.github.codeFor(login)}&state=$state")
}

private val CSRF = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"")

suspend fun HttpClient.csrf(page: String = "/account"): String =
    CSRF.find(get(page).bodyAsText())?.groupValues?.get(1) ?: error("No form on $page")

suspend fun HttpClient.post(path: String, csrf: String, vararg fields: Pair<String, String>): HttpResponse =
    submitForm(path, parameters {
        append("csrf", csrf)
        fields.forEach { (name, value) -> append(name, value) }
    })

val SESSION_LIFETIME = 168.hours
