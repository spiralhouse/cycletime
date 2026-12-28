package io.spiralhouse.cycletime.integration.settings

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.integration.dashboard.DashboardServer
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.settings.RetentionJob
import io.spiralhouse.cycletime.settings.SettingsService
import io.spiralhouse.cycletime.settings.SettingsStore
import io.spiralhouse.cycletime.settings.SharedOwner
import io.spiralhouse.cycletime.settings.TrackerKeys
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.sync.port.SecretStore
import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.nio.file.Files
import kotlin.time.Duration.Companion.days

private const val API = "/api/v1/settings"
private const val PAGE = "/dashboard/settings"
private const val KEY = "lin_api_0123456789abcdefWXYZ"

private suspend fun DashboardServer.send(path: String, body: String): HttpResponse =
    browser.post(path) {
        header(HttpHeaders.Host, "localhost")
        header(HttpHeaders.Origin, "http://localhost")
        setBody(body)
    }

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

private suspend fun DashboardServer.secret(name: String): String? {
    val secrets: SecretStore by application.dependencies
    return secrets.get(name)
}

/** An issue that was deleted [age] days ago. */
suspend fun DashboardServer.deletedIssue(age: Int) {
    val project = asAgent { projects.listProjects() }.projects.firstOrNull() ?: project()
    val issue = story(project, "Deleted $age days ago")
    asAgent { issues.deleteIssue(issue.id) }
    val database: Database by application.dependencies
    transaction(database) {
        IssuesTable.update({ IssuesTable.id eq issue.id.value }) { it[deletedAt] = Clock.System.now() - age.days }
    }
}

class SettingsTest : StringSpec({

    "unsaved settings read as their defaults" {
        dashboardServer {
            val settings = browser.get(API).json()
            settings.text("theme") shouldBe "system"
            settings.text("retentionDays") shouldBe "30"
            settings.text("linearKey") shouldBe "null"
        }
    }

    "settings and keys survive a restart, and the key file is encrypted" {
        val folder = Files.createTempDirectory("ct-settings")
        val database = "jdbc:h2:file:${folder.resolve("db")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        dashboardServer(database, folder) {
            send(API, """{"theme":"dark","retentionDays":45,"linearKey":"$KEY"}""").status shouldBe HttpStatusCode.OK
        }
        dashboardServer(database, folder) {
            val settings = browser.get(API).json()
            settings.text("theme") shouldBe "dark"
            settings.text("retentionDays") shouldBe "45"
            settings.text("linearKey") shouldBe "********WXYZ"
            secret("linear") shouldBe KEY
        }
        Files.walk(folder).use { files ->
            files.filter { Files.isRegularFile(it) }.forEach {
                String(Files.readAllBytes(it), Charsets.ISO_8859_1) shouldNotContain KEY
            }
        }
    }

    "a key is never sent back, and posting its hidden form changes nothing" {
        dashboardServer {
            send(API, """{"githubKey":"$KEY"}""")
            val shown = browser.get(API).bodyAsText()
            shown shouldContain "********WXYZ"
            for (answer in listOf(shown, browser.get(PAGE).bodyAsText())) answer shouldNotContain KEY.take(12)

            send(API, shown).status shouldBe HttpStatusCode.OK
            secret("github") shouldBe KEY

            send(API, """{"githubKey":"********ABCD"}""").status shouldBe HttpStatusCode.BadRequest
            secret("github") shouldBe KEY

            send(API, """{"githubKey":""}""").status shouldBe HttpStatusCode.OK
            secret("github") shouldBe null
        }
    }

    "wrong values are refused by name and nothing is saved" {
        dashboardServer {
            val refused = send(API, """{"theme":"pink","retentionDays":0,"linearKey":"has space"}""")
            refused.status shouldBe HttpStatusCode.BadRequest
            refused.json().getValue("errors").jsonObject.keys.toList() shouldContainExactly
                listOf("theme", "retentionDays", "linearKey")
            for (days in listOf("366", "-1", "1.5", "\"ten\"", "\"\"")) {
                send(API, """{"theme":"dark","retentionDays":$days}""").status shouldBe HttpStatusCode.BadRequest
            }
            send(API, """{"colour":"dark"}""").status shouldBe HttpStatusCode.BadRequest
            send(API, """not json""").status shouldBe HttpStatusCode.BadRequest
            browser.get(API).json().text("theme") shouldBe "system"
        }
    }

    "validate only checks" {
        dashboardServer {
            val good = send("$API/validate", """{"theme":"dark"}""")
            good.json().text("valid") shouldBe "true"
            send("$API/validate", """{"retentionDays":999}""").json().text("valid") shouldBe "false"
            browser.get(API).json().text("theme") shouldBe "system"
        }
    }

    "reset restores the defaults and keeps the keys" {
        dashboardServer {
            send(API, """{"theme":"dark","retentionDays":90,"linearKey":"$KEY"}""")
            send("$API/reset", "").status shouldBe HttpStatusCode.OK
            val settings = browser.get(API).json()
            settings.text("theme") shouldBe "system"
            settings.text("retentionDays") shouldBe "30"
            settings.text("linearKey") shouldBe "********WXYZ"
        }
    }

    "another site cannot change settings" {
        dashboardServer {
            for (path in listOf(API, "$API/reset", PAGE, "$PAGE/backup")) {
                browser.post(path) {
                    header(HttpHeaders.Host, "localhost")
                    setBody("""{"theme":"dark"}""")
                }.status shouldBe HttpStatusCode.Forbidden
                browser.post(path) {
                    header(HttpHeaders.Host, "localhost")
                    header(HttpHeaders.Origin, "https://evil.example")
                    setBody("""{"theme":"dark"}""")
                }.status shouldBe HttpStatusCode.Forbidden
            }
            browser.get(API).json().text("theme") shouldBe "system"
        }
    }

    "a shorter retention that would purge something needs a second yes" {
        dashboardServer(cleanUpAtStart = false) {
            deletedIssue(age = 10)
            deletedIssue(age = 20)
            val warned = send(API, """{"retentionDays":7}""")
            warned.status shouldBe HttpStatusCode.Conflict
            warned.json().getValue("wouldPurge").jsonPrimitive.int shouldBe 2
            browser.get(API).json().text("retentionDays") shouldBe "30"

            val page = submit(PAGE, "retentionDays" to "15", "shown.retentionDays" to "30")
            page.status shouldBe HttpStatusCode.Conflict
            page.bodyAsText() shouldContain "1 deleted item is already older than that"
            page.bodyAsText() shouldContain "value=\"15\""

            submit(PAGE, "retentionDays" to "15", "shown.retentionDays" to "30", "confirm" to "yes").status shouldBe HttpStatusCode.Found
            browser.get(API).json().text("retentionDays") shouldBe "15"
        }
    }

    "the clean-up follows the setting without a restart" {
        dashboardServer(cleanUpAtStart = false) {
            deletedIssue(age = 10)
            deletedIssue(age = 40)
            val database: Database by application.dependencies
            val retention: DataRetentionService by application.dependencies
            val time: io.spiralhouse.cycletime.domain.services.TimeProvider by application.dependencies
            val secrets: SecretStore by application.dependencies
            val service = SettingsService(SettingsStore(database, time), TrackerKeys(secrets), retention, 30)
            val job = RetentionJob(service, retention, application.sessions(), application.workspaces())
            suspend fun left() = asAgent { issues.listDeletedIssues() }.issues.map { it.title }

            job.run { listOf(SharedOwner.Local) }
            left() shouldContainExactly listOf("Deleted 10 days ago")

            send(API, """{"retentionDays":5,"confirm":true}""").status shouldBe HttpStatusCode.OK
            job.run { listOf(SharedOwner.Local) }
            left().shouldBeEmpty()
        }
    }

    "a page left open does not replace what was saved in the meantime" {
        dashboardServer {
            // Three forms of a page that was opened before anything was saved
            val stale = mapOf(
                "retentionDays" to arrayOf("retentionDays" to "7", "shown.retentionDays" to "30", "confirm" to "yes"),
                "theme" to arrayOf("theme" to "light", "shown.theme" to "system"),
                "linear" to arrayOf("linearKey" to "lin_api_an_older_key_WXYZ", "shown.linear" to "")
            )
            val opened = browser.get(PAGE).bodyAsText()
            for ((name, shown) in mapOf("retentionDays" to "30", "theme" to "system", "linear" to "")) {
                opened shouldContain "<input type=\"hidden\" name=\"shown.$name\" value=\"$shown\">"
            }
            send(API, """{"theme":"dark","retentionDays":90,"linearKey":"$KEY"}""").status shouldBe HttpStatusCode.OK

            for ((name, form) in stale) {
                val page = submit(PAGE, *form)
                page.status shouldBe HttpStatusCode.Conflict
                val html = page.bodyAsText()
                html shouldContain "This was changed in the meantime."
                html shouldContain "id=\"${if (name == "retentionDays") "retention" else name}-error\""
                html shouldContain "value=\"90\""
                html shouldContain "name=\"shown.retentionDays\" value=\"90\""
                html shouldContain "********WXYZ"
            }
            // Neither a page that says nothing about what it showed, nor one that would remove a key it never showed
            submit(PAGE, "retentionDays" to "7", "confirm" to "yes").status shouldBe HttpStatusCode.Conflict
            submit(PAGE, "remove" to "linear", "shown.linear" to "********ABCD").status shouldBe HttpStatusCode.Conflict
            val settings = browser.get(API).json()
            settings.text("theme") shouldBe "dark"
            settings.text("retentionDays") shouldBe "90"
            secret("linear") shouldBe KEY

            // Pressing the button twice is no conflict, and neither is what the page shows now
            submit(PAGE, "retentionDays" to "90", "shown.retentionDays" to "30").status shouldBe HttpStatusCode.Found
            submit(PAGE, "retentionDays" to "45", "shown.retentionDays" to "90").status shouldBe HttpStatusCode.Found
            browser.get(API).json().text("retentionDays") shouldBe "45"
        }
    }

    "the second yes counts only for the value the page was showing" {
        dashboardServer(cleanUpAtStart = false) {
            deletedIssue(age = 20)
            val warned = submit(PAGE, "retentionDays" to "15", "shown.retentionDays" to "30")
            warned.status shouldBe HttpStatusCode.Conflict
            warned.bodyAsText() shouldContain "name=\"shown.retentionDays\" value=\"30\""
            send(API, """{"retentionDays":90}""").status shouldBe HttpStatusCode.OK
            submit(PAGE, "retentionDays" to "15", "shown.retentionDays" to "30", "confirm" to "yes")
                .status shouldBe HttpStatusCode.Conflict
            browser.get(API).json().text("retentionDays") shouldBe "90"
        }
    }

    "settings read over HTTP and posted back later do not replace newer ones" {
        dashboardServer {
            val read = browser.get(API).json()
            fun with(name: String, value: String) = JsonObject(read + (name to JsonPrimitive(value))).toString()
            send(API, """{"retentionDays":90}""").status shouldBe HttpStatusCode.OK

            for (path in listOf("$API/validate", API)) {
                val answer = send(path, with("theme", "dark"))
                answer.status shouldBe if (path == API) HttpStatusCode.Conflict else HttpStatusCode.OK
                answer.json().text("valid") shouldBe "false"
                answer.json().getValue("changed").jsonObject.let {
                    it.keys shouldBe setOf("retentionDays")
                    it.text("retentionDays") shouldBe "90"
                }
            }
            browser.get(API).json().text("theme") shouldBe "system"

            for (shown in listOf("7", "[30]", """{"colour":"red"}""", """{"theme":["dark"]}""")) {
                send(API, """{"theme":"dark","shown":$shown}""").status shouldBe HttpStatusCode.BadRequest
            }
            // Without having read anything there is nothing to compare
            send(API, """{"theme":"dark"}""").status shouldBe HttpStatusCode.OK
        }
    }

    "the page keeps what was typed next to the reason it was refused" {
        dashboardServer {
            val page = submit(PAGE, "retentionDays" to "soon<b>", "shown.retentionDays" to "30")
            page.status shouldBe HttpStatusCode.BadRequest
            val html = page.bodyAsText()
            html shouldContain "value=\"soon&lt;b&gt;\""
            html shouldContain "Enter a whole number of days from 1 to 365."
            html shouldContain "aria-invalid=\"true\""

            val key = submit(PAGE, "linearKey" to "has space inside", "shown.linear" to "")
            key.status shouldBe HttpStatusCode.BadRequest
            key.bodyAsText() shouldContain "A key has no spaces"
        }
    }

    "the chosen theme is in the first byte of every page, also after signing out" {
        dashboardServer {
            submit(PAGE, "theme" to "dark", "shown.theme" to "system").status shouldBe HttpStatusCode.Found
            val page = browser.get("/dashboard")
            page.bodyAsText() shouldContain "<html lang=\"en\" data-theme=\"dark\">"
            val cookie = page.headers.getAll(HttpHeaders.SetCookie)!!.first { it.startsWith("ct_theme=") }
            val signedOut = browser.get("/login") {
                header("X-Signed-Out", "1")
                header(HttpHeaders.Cookie, cookie.substringBefore(";"))
            }
            signedOut.bodyAsText() shouldContain "data-theme=\"dark\""
        }
    }

    "a backup can be taken from the page and is listed there" {
        val folder = Files.createTempDirectory("ct-backup")
        val database = "jdbc:h2:file:${folder.resolve("db")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        dashboardServer(database, folder) {
            // The server also takes a daily one of its own when it starts, in the background. Wait for
            // it, or it may finish after the manual one and be the newest, which the page then names.
            eventually(10.seconds) {
                val names = Files.list(folder.resolve("backups")).use { files -> files.map { "$it" }.toList() }
                names.count { "daily" in it && it.endsWith(".zip") } shouldBe 1
            }
            submit("$PAGE/backup").status shouldBe HttpStatusCode.Found
            val made = Files.list(folder.resolve("backups")).use { it.toList() }.single { "manual" in "$it" }
            Files.size(made) shouldNotBe 0L
            val page = browser.get(PAGE).bodyAsText()
            page shouldContain "cycletime restore &quot;$made&quot; --stop"
        }
    }
})
