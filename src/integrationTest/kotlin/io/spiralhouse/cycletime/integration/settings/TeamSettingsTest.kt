package io.spiralhouse.cycletime.integration.settings

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ManagedTeam
import io.spiralhouse.cycletime.TeamDirectory
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.database.TestDatabaseNamingStrategy
import io.spiralhouse.cycletime.infrastructure.di.configureDependencies
import io.spiralhouse.cycletime.settings.SettingsService
import io.spiralhouse.cycletime.settings.SharedOwner
import io.spiralhouse.cycletime.settings.installSettings
import io.spiralhouse.cycletime.sync.port.SecretStore
import io.spiralhouse.cycletime.teamDirectory
import io.spiralhouse.cycletime.test.utils.DatabaseTestHelper
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext

private const val PAGE = "/dashboard/settings"
private const val API = "/api/v1/settings"

private class MemorySecrets : SecretStore {
    val all = ConcurrentHashMap<String, String>()
    override fun get(name: String): String? = all[name]
    override fun put(name: String, value: String) { all[name] = value }
    override fun delete(name: String) { all.remove(name) }
}

/** Ann owns red and blue, Bob owns blue, Cal is a plain member of red. "ann@red" is Ann, signed in for red alone. */
private object Teams : TeamDirectory {
    private val red = ManagedTeam("red", "Red")
    private val blue = ManagedTeam("blue", "Blue")
    override suspend fun manageableTeams(userId: String) = when (userId) {
        "ann" -> listOf(red, blue)
        "bob" -> listOf(blue)
        else -> emptyList()
    }

    override suspend fun teamIds() = listOf("red", "blue")
}

private fun teamServer(directory: TeamDirectory? = Teams, test: suspend (HttpClient, MemorySecrets) -> Unit) =
    testApplication {
        val secrets = MemorySecrets()
        application {
            val security = Security(RunMode.TEAM)
            security.addAuthenticator { call ->
                val user = call.request.headers["X-User"] ?: return@addAuthenticator null
                val teams = if (user in setOf("cal", "ann@red")) setOf("red") else setOf("red", "blue")
                val id = user.substringBefore("@")
                val byToken = call.request.headers["X-Token"] != null
                Authenticated(Principal(id, id, teams, isLocalOwner = false), ambient = !byToken)
            }
            installSecurity(security)
            val provider = DatabaseTestHelper.createTestProvider(TestDatabaseNamingStrategy.UUID, enableLogging = false)
            configureDependencies(provider.getDatabase(), provider, includeMCP = false)
            dependencies { provide<SecretStore> { secrets } }
            teamDirectory = directory
            installSettings()
        }
        test(client, secrets)
    }

private suspend fun HttpClient.read(user: String, path: String = API, token: Boolean = false) =
    get(path) { header("X-User", user); if (token) header("X-Token", "1") }

private suspend fun HttpClient.send(user: String, body: String, path: String = API, token: Boolean = false) =
    post(path) {
        header("X-User", user)
        if (token) header("X-Token", "1")
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Origin, "http://localhost")
        if (path.startsWith(PAGE)) contentType(ContentType.Application.FormUrlEncoded)
        setBody(body)
    }

class TeamSettingsTest : StringSpec({

    "one team's settings and keys stay out of another's" {
        teamServer { client, secrets ->
            client.send("ann", """{"team":"red","retentionDays":90,"linearKey":"red-key-0123456789-RRRR"}""")
                .status shouldBe HttpStatusCode.OK

            val blue = client.read("bob").bodyAsText()
            blue shouldContain "\"team\":\"blue\""
            blue shouldContain "\"retentionDays\":30"
            blue shouldNotContain "RRRR"
            secrets.all.keys shouldBe setOf("linear-team-red")
        }
    }

    "only owners and administrators touch a team's settings" {
        teamServer { client, secrets ->
            client.send("bob", """{"team":"red","retentionDays":1}""").status shouldBe HttpStatusCode.Forbidden
            client.read("bob", "$API?team=red").status shouldBe HttpStatusCode.Forbidden
            client.send("cal", """{"linearKey":"some-key-0123456789"}""").status shouldBe HttpStatusCode.BadRequest
            client.read("cal").bodyAsText() shouldNotContain "retentionDays"
            client.read("cal", "/dashboard/settings").bodyAsText() shouldNotContain "Tracker keys"
            secrets.all.size shouldBe 0
        }
    }

    "a sign-in limited to one team reaches no other team of the same owner" {
        teamServer { client, secrets ->
            val changes = listOf(
                """{"team":"blue","retentionDays":1,"confirm":true}""", """{"team":"blue","linearKey":"some-key-0123456789"}"""
            )
            for (body in changes) for (path in listOf(API, "$API/validate", "$API/reset")) {
                client.send("ann@red", body, path).status shouldBe HttpStatusCode.Forbidden
            }
            client.send("ann@red", "team=blue&retentionDays=1&confirm=yes", PAGE).status shouldBe HttpStatusCode.Forbidden
            client.read("ann@red", "$API?team=blue").status shouldBe HttpStatusCode.Forbidden
            client.read("ann@red", "$PAGE?team=blue").bodyAsText() shouldNotContain "Blue"
            client.read("bob").bodyAsText() shouldContain "\"retentionDays\":30"
            secrets.all.size shouldBe 0
            client.send("ann@red", """{"retentionDays":40}""").status shouldBe HttpStatusCode.OK
        }
    }

    "a token changes nothing and learns nothing about keys" {
        teamServer { client, secrets ->
            client.send("bob", """{"linearKey":"blue-key-0123456789-BBBB"}""").status shouldBe HttpStatusCode.OK
            for (path in listOf(API, "$API/validate", "$API/reset")) {
                client.send("bob", """{"retentionDays":1,"linearKey":"","confirm":true}""", path, token = true)
                    .status shouldBe HttpStatusCode.Forbidden
            }
            for (path in listOf(PAGE, "$PAGE/backup")) {
                client.send("bob", "retentionDays=1&confirm=yes", path, token = true).status shouldBe HttpStatusCode.Forbidden
            }
            client.read("bob", PAGE, token = true).status shouldBe HttpStatusCode.Forbidden
            val answer = client.read("bob", token = true)
            answer.status shouldBe HttpStatusCode.OK
            answer.bodyAsText() shouldContain "\"retentionDays\":30"
            answer.bodyAsText() shouldNotContain "Key"
            secrets.all.keys shouldBe setOf("linear-team-blue")
        }
    }

    "acting for a team narrows a caller and never widens one" {
        val red = SharedOwner.Team("red", "Red")
        val both = Principal("ann", "Ann", setOf("red", "blue"), isLocalOwner = false)
        withContext(RequestContext(both, clientSession = "agent")) {
            SettingsService.actingFor(red) { currentRequestContext() } shouldBe
                RequestContext(both.copy(teamIds = setOf("red")), clientSession = "agent")
        }
        withContext(RequestContext(both.copy(teamIds = setOf("blue")))) {
            shouldThrow<IllegalStateException> { SettingsService.actingFor(red) { } }
            shouldThrow<IllegalStateException> { SettingsService.actingFor(SharedOwner.Local) { } }
        }
        shouldThrow<IllegalStateException> { SettingsService.actingFor(red) { } }
    }

    "someone with several teams must say which one" {
        teamServer { client, _ ->
            client.send("ann", """{"retentionDays":9}""").status shouldBe HttpStatusCode.BadRequest
            client.send("ann", """{"theme":"dark"}""").status shouldBe HttpStatusCode.OK
        }
    }

    "a theme is personal" {
        teamServer { client, _ ->
            client.send("ann", """{"theme":"dark"}""")
            client.read("bob").bodyAsText() shouldContain "\"theme\":\"system\""
        }
    }

    "without a team directory nobody changes team settings" {
        teamServer(directory = null) { client, _ ->
            client.send("ann", """{"team":"red","retentionDays":9}""").status shouldBe HttpStatusCode.Forbidden
        }
    }

    "the server's own keys and files are not shown to teams" {
        teamServer { client, _ ->
            val page = client.read("bob", "/dashboard/settings").bodyAsText()
            page shouldNotContain "Your data"
            page shouldNotContain "cycletime restore"
        }
    }
})
