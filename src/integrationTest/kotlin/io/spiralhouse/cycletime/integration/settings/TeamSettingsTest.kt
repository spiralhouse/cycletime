package io.spiralhouse.cycletime.integration.settings

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.Team
import io.spiralhouse.cycletime.accounts.User
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.security.SecurityServer
import io.spiralhouse.cycletime.security.securityServer
import io.spiralhouse.cycletime.settings.SettingsService
import io.spiralhouse.cycletime.settings.SharedOwner
import io.spiralhouse.cycletime.settings.Tracker
import io.spiralhouse.cycletime.sync.port.SecretStore
import kotlinx.coroutines.withContext

private const val PAGE = "/dashboard/settings"
private const val API = "/api/v1/settings"

/**
 * The real team server, with people who joined as people do: Ann owns Red and Blue, Bob owns Blue,
 * Cal is a member and Dan an administrator of Red.
 */
private class Teams(val server: SecurityServer) {
    lateinit var ann: User
    lateinit var bob: User
    lateinit var cal: User
    lateinit var dan: User
    lateinit var red: Team
    lateinit var blue: Team

    suspend fun join() {
        ann = server.user("ann")
        red = server.team.accounts.createTeam(ann.id, "Red")
        blue = server.team.accounts.createTeam(ann.id, "Blue")
        bob = member("bob", blue, Role.OWNER)
        cal = member("cal", red, Role.MEMBER)
        dan = member("dan", red, Role.ADMIN)
    }

    private suspend fun member(login: String, team: Team, role: Role): User {
        val accounts = server.team.accounts
        val user = server.user(login)
        accounts.acceptInvitation(user.id, accounts.invite(ann.id, team.id, Role.MEMBER).second)
        if (role != Role.MEMBER) accounts.changeRole(ann.id, team.id, user.id, role)
        return user
    }

    /** As [user] in a browser, or as an agent with a token for the team [agentOf]. */
    private suspend fun HttpRequestBuilder.signedIn(user: User, agentOf: Team?) =
        if (agentOf != null) header(HttpHeaders.Authorization, "Bearer ${server.token(user, agentOf)}")
        else header(HttpHeaders.Cookie, "ct_session=${server.team.credentials.startSession(user.id)}")

    suspend fun read(user: User, path: String = API, agentOf: Team? = null): HttpResponse =
        server.client.get(path) { signedIn(user, agentOf) }

    suspend fun send(user: User, body: String, path: String = API, agentOf: Team? = null): HttpResponse =
        server.client.post(path) {
            signedIn(user, agentOf)
            header(HttpHeaders.Host, "localhost")
            header(HttpHeaders.Origin, BASE)
            if (path.startsWith(PAGE)) contentType(ContentType.Application.FormUrlEncoded)
            setBody(body)
        }

    suspend fun key(tracker: Tracker, team: Team): String? {
        val secrets: SecretStore by server.application.dependencies
        return secrets.get("${tracker.id}-team-${team.id}")
    }

    suspend fun noKeys() = listOf(red, blue).all { team -> Tracker.entries.all { key(it, team) == null } }
}

private fun teamServer(test: suspend Teams.() -> Unit) = securityServer { Teams(this).apply { join() }.test() }

class TeamSettingsTest : StringSpec({

    "one team's settings and keys stay out of another's" {
        teamServer {
            send(ann, """{"team":"${red.id}","retentionDays":90,"linearKey":"red-key-0123456789-RRRR"}""")
                .status shouldBe HttpStatusCode.OK

            val shown = read(bob).bodyAsText()
            shown shouldContain "\"team\":\"${blue.id}\""
            shown shouldContain "\"retentionDays\":30"
            shown shouldNotContain "RRRR"
            key(Tracker.LINEAR, red) shouldBe "red-key-0123456789-RRRR"
            key(Tracker.LINEAR, blue) shouldBe null
        }
    }

    "only owners touch a team's settings" {
        teamServer {
            send(bob, """{"team":"${red.id}","retentionDays":1}""").status shouldBe HttpStatusCode.Forbidden
            read(bob, "$API?team=${red.id}").status shouldBe HttpStatusCode.Forbidden
            for (other in listOf(cal, dan)) {
                send(other, """{"team":"${red.id}","retentionDays":1}""").status shouldBe HttpStatusCode.Forbidden
                send(other, "team=${red.id}&retentionDays=1&confirm=yes", PAGE).status shouldBe HttpStatusCode.Forbidden
                send(other, """{"linearKey":"some-key-0123456789"}""").status shouldBe HttpStatusCode.BadRequest
                read(other).bodyAsText() shouldNotContain "retentionDays"
                read(other, PAGE).bodyAsText() shouldNotContain "Tracker keys"
            }
            noKeys() shouldBe true
            read(ann, "$API?team=${red.id}").bodyAsText() shouldContain "\"retentionDays\":30"
            send(ann, """{"team":"${red.id}","retentionDays":40}""").status shouldBe HttpStatusCode.OK
            read(ann, "$API?team=${red.id}").bodyAsText() shouldContain "\"retentionDays\":40"
        }
    }

    "a token limited to one team reads no other team of the same owner" {
        teamServer {
            read(ann, "$API?team=${red.id}", agentOf = red).status shouldBe HttpStatusCode.OK
            read(ann, "$API?team=${blue.id}", agentOf = red).status shouldBe HttpStatusCode.Forbidden
            val answer = read(ann, agentOf = red).bodyAsText()
            answer shouldContain "\"team\":\"${red.id}\""
            answer shouldNotContain blue.id
        }
    }

    "a token changes nothing and learns nothing about keys" {
        teamServer {
            send(bob, """{"linearKey":"blue-key-0123456789-BBBB"}""").status shouldBe HttpStatusCode.OK
            for (path in listOf(API, "$API/validate", "$API/reset")) {
                send(bob, """{"retentionDays":1,"linearKey":"","confirm":true}""", path, agentOf = blue)
                    .status shouldBe HttpStatusCode.Forbidden
            }
            for (path in listOf(PAGE, "$PAGE/backup")) {
                send(bob, "retentionDays=1&confirm=yes", path, agentOf = blue).status shouldBe HttpStatusCode.Forbidden
            }
            read(bob, PAGE, agentOf = blue).status shouldBe HttpStatusCode.Forbidden
            val answer = read(bob, agentOf = blue)
            answer.status shouldBe HttpStatusCode.OK
            answer.bodyAsText() shouldContain "\"retentionDays\":30"
            answer.bodyAsText() shouldNotContain "Key"
            key(Tracker.LINEAR, blue) shouldBe "blue-key-0123456789-BBBB"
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
        teamServer {
            send(ann, """{"retentionDays":9}""").status shouldBe HttpStatusCode.BadRequest
            send(ann, """{"theme":"dark"}""").status shouldBe HttpStatusCode.OK
        }
    }

    "a theme is personal" {
        teamServer {
            send(ann, """{"theme":"dark"}""").status shouldBe HttpStatusCode.OK
            read(ann).bodyAsText() shouldContain "\"theme\":\"dark\""
            read(bob).bodyAsText() shouldContain "\"theme\":\"system\""
        }
    }

    "the server's own keys and files are not shown to teams" {
        teamServer {
            val page = read(bob, PAGE).bodyAsText()
            page shouldContain "Tracker keys"
            page shouldNotContain "Your data"
            page shouldNotContain "cycletime restore"
        }
    }
})
