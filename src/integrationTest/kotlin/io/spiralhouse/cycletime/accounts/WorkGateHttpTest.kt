package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.writeStringUtf8
import io.spiralhouse.cycletime.infrastructure.auth.Security
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.http.installRequestBodyLimit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.time.Duration.Companion.milliseconds

class WorkGateHttpTest : StringSpec({

    // Whoever finds no place gives up almost at once, rather than after the real twenty seconds.
    fun busyFixture() = TeamFixture(gate = WorkGate(places = 8, maxWait = 10.milliseconds))

    suspend fun TeamFixture.token(): String {
        val owner = user("ann")
        val team = server.accounts.createTeam(owner.id, "Team")
        return server.credentials.createToken(owner.id, team.id, "test", null).second
    }

    fun TeamFixture.run(
        written: CompletableDeferred<Unit>,
        writing: CompletableDeferred<Unit> = CompletableDeferred(),
        block: suspend ApplicationTestBuilder.() -> Unit
    ) = testApplication {
        application {
            val security = Security(RunMode.TEAM)
            installSecurity(security)
            server.secure(security)
            installRequestBodyLimit(security)
            server.limitWork(this)
            routing {
                get("/api/probe") { call.respondText("done") }
                get("/api/slow") {
                    call.respondBytesWriter(ContentType.Text.Plain) {
                        writing.complete(Unit)
                        written.await()
                        writeStringUtf8("done")
                    }
                }
                get("/health") { call.respondText("up") }
                post("/mcp") { call.respondText("done") }
            }
        }
        block()
    }

    "with every place taken, a request is refused untouched; what is not counted still answers" {
        busyFixture().use { fixture ->
            val bearer = "Bearer ${fixture.token()}"
            fixture.run(CompletableDeferred()) {
                val taken = List(8) { fixture.server.gate.enter("other$it")!! }

                client.get("/health").status shouldBe HttpStatusCode.OK
                val refused = client.get("/api/probe") { header(HttpHeaders.Authorization, bearer) }
                refused.status shouldBe HttpStatusCode.ServiceUnavailable
                refused.headers[HttpHeaders.RetryAfter] shouldBe "5"
                refused.bodyAsText() shouldContain "nothing was changed"

                taken.forEach { it.leave() }
                client.get("/api/probe") { header(HttpHeaders.Authorization, bearer) }.bodyAsText() shouldBe "done"
                fixture.server.gate.used shouldBe 0
            }
        }
    }

    "with every place taken, an agent can still connect, but not call a tool or read a resource" {
        busyFixture().use { fixture ->
            val bearer = "Bearer ${fixture.token()}"
            fixture.run(CompletableDeferred()) {
                List(8) { fixture.server.gate.enter("other$it")!! }
                suspend fun send(method: String) = client.post("/mcp") {
                    header(HttpHeaders.Authorization, bearer)
                    setBody("""{"jsonrpc":"2.0","id":1,"method":"$method"}""")
                }.status

                listOf("initialize", "notifications/initialized", "tools/list", "resources/list", "ping")
                    .map { send(it) }.toSet() shouldBe setOf(HttpStatusCode.OK)
                fixture.server.gate.used shouldBe 8
                send("tools/call") shouldBe HttpStatusCode.ServiceUnavailable
                send("resources/read") shouldBe HttpStatusCode.ServiceUnavailable
            }
        }
    }

    "a place is given back before the answer is written" {
        TeamFixture().use { fixture ->
            val bearer = "Bearer ${fixture.token()}"
            val written = CompletableDeferred<Unit>()
            val writing = CompletableDeferred<Unit>()
            fixture.run(written, writing) {
                coroutineScope {
                    val slow = async {
                        client.get("/api/slow") { header(HttpHeaders.Authorization, bearer) }.bodyAsText()
                    }
                    writing.await()
                    fixture.server.gate.used shouldBe 0
                    written.complete(Unit)
                    slow.await() shouldBe "done"
                }
            }
        }
    }
})
