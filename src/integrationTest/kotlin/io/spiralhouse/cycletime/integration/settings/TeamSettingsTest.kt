package io.spiralhouse.cycletime.integration.settings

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
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.spiralhouse.cycletime.ManagedTeam
import io.spiralhouse.cycletime.TeamDirectory
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.infrastructure.auth.Authenticated
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.database.TestDatabaseNamingStrategy
import io.spiralhouse.cycletime.infrastructure.di.configureDependencies
import io.spiralhouse.cycletime.settings.installSettings
import io.spiralhouse.cycletime.sync.port.SecretStore
import io.spiralhouse.cycletime.teamDirectory
import io.spiralhouse.cycletime.test.utils.DatabaseTestHelper
import java.util.concurrent.ConcurrentHashMap

private const val API = "/api/v1/settings"

private class MemorySecrets : SecretStore {
    val all = ConcurrentHashMap<String, String>()
    override fun get(name: String): String? = all[name]
    override fun put(name: String, value: String) { all[name] = value }
    override fun delete(name: String) { all.remove(name) }
}

/** Ann owns red and blue, Bob owns blue, Cal is a plain member of red. */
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
                val teams = if (user == "cal") setOf("red") else setOf("red", "blue")
                Authenticated(Principal(user, user, teams, isLocalOwner = false), ambient = true)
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

private suspend fun HttpClient.read(user: String, path: String = API) =
    get(path) { header("X-User", user) }

private suspend fun HttpClient.send(user: String, body: String) =
    post(API) { header("X-User", user); header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "http://localhost"); setBody(body) }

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
