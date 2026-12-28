package io.spiralhouse.cycletime.integration.dashboard

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files

private val LIVE = Regex("""hx-get="([^"]+)"""")

/** The address the page asks for its live part. */
private suspend fun HttpResponse.liveAddress(): String =
    LIVE.find(bodyAsText())!!.groupValues[1].replace("&amp;", "&")

private suspend fun DashboardServer.status(id: String) =
    issues.getIssue(io.spiralhouse.cycletime.domain.valueobjects.IssueId.fromString(id))!!.status

class DashboardPagesTest : StringSpec({

    "a browser at / goes to the dashboard, anything else gets a 404" {
        dashboardServer {
            val page = browser.get("/") { header(HttpHeaders.Accept, "text/html,*/*;q=0.8") }
            page.status shouldBe HttpStatusCode.Found
            page.headers[HttpHeaders.Location] shouldBe "/dashboard"

            browser.get("/") { header(HttpHeaders.Accept, "application/json") }.status shouldBe HttpStatusCode.NotFound
        }
    }

    "signed out, pages lead to sign-in, while styles and the icon load" {
        dashboardServer {
            val page = browser.get("/dashboard/projects/ALPHA/board") {
                header("X-Signed-Out", "1")
                header(HttpHeaders.Accept, "text/html")
            }
            page.status shouldBe HttpStatusCode.Found
            page.headers[HttpHeaders.Location] shouldBe "/login"

            val login = browser.get("/login") { header("X-Signed-Out", "1") }.bodyAsText()
            login shouldContain "cycletime dashboard"
            Regex("""/assets/[^"]+""").findAll(login).forEach {
                browser.get(it.value) { header("X-Signed-Out", "1") }.status shouldBe HttpStatusCode.OK
            }
            browser.get("/favicon.ico") { header("X-Signed-Out", "1") }
                .headers[HttpHeaders.ContentType] shouldBe "image/svg+xml"
        }
    }

    "signed out, / leads a browser to sign-in and tells others to authenticate" {
        dashboardServer {
            val page = browser.get("/") { header("X-Signed-Out", "1"); header(HttpHeaders.Accept, "text/html") }
            page.status shouldBe HttpStatusCode.Found
            page.headers[HttpHeaders.Location] shouldBe "/login"
            browser.get("/") { header("X-Signed-Out", "1") }.status shouldBe HttpStatusCode.Unauthorized
        }
    }

    "the open address of the styles gives a stranger only those files" {
        dashboardServer {
            project()
            for (path in listOf(
                "/assets/", "/assets/app.cs", "/assets/x", "/assets/../application.conf", "/assets/../dashboard",
                "/assets/../../application.conf", "/assets/..%2Fapplication.conf", "/assets/..%2F..%2Fapplication.conf",
                "/assets/%2e%2e%2fapplication.conf", "/assets/%2e%2e/dashboard", "/assets/%2e%2e/api/v1/settings",
                "/assets/..%5Capplication.conf", "/assets/%252e%252e%252fapplication.conf", "/assets//etc/passwd",
                "/assets/%2Fetc%2Fpasswd", "/assets/app.css%00.conf"
            )) {
                val answer = browser.get(path) { header("X-Signed-Out", "1"); header(HttpHeaders.Accept, "text/html") }
                withClue(path) {
                    answer.status.value shouldBeIn listOf(400, 401, 404)
                    answer.bodyAsText() shouldNotContain "Alpha"
                }
            }
        }
    }

    "pages load nothing from other hosts and forbid it" {
        dashboardServer {
            project()
            for (path in listOf("/dashboard", "/dashboard/projects/ALPHA", "/dashboard/projects/ALPHA/board", "/login")) {
                val page = browser.get(path)
                page.bodyAsText() shouldNotContain "http://"
                page.bodyAsText() shouldNotContain "https://"
                page.bodyAsText() shouldNotContain "style="
                val policy = page.headers["Content-Security-Policy"].orEmpty()
                policy shouldContain "default-src 'none'"
                policy shouldContain "script-src 'self'"
                policy shouldNotContain "unsafe"
                page.headers["X-Frame-Options"] shouldBe "DENY"
                page.headers[HttpHeaders.CacheControl] shouldBe "no-store"
            }
        }
    }

    "text from issues and projects is never markup" {
        val attack = "<script>alert(1)</script><img src=x onerror=alert(1)>\"'"
        dashboardServer {
            val project = project(name = "P $attack")
            val issue = story(project, "T $attack") {
                it.copy(description = "D $attack", labels = listOf("L $attack"), assigneeId = "A $attack")
            }
            asAgent { issues.blockIssue(issue.id, "B $attack") }
            val key = "ALPHA-1"
            val pages = listOf(
                "/dashboard", "/dashboard?q=${"%3Cscript%3Ealert(1)%3C/script%3E"}",
                "/dashboard/projects/ALPHA", "/dashboard/projects/ALPHA/board", "/dashboard/projects/ALPHA/issues",
                "/dashboard/projects/ALPHA/issues?q=%22%3E%3Cscript%3Ealert(1)%3C/script%3E", "/dashboard/issues/$key"
            )
            for (path in pages) {
                val html = browser.get(path).bodyAsText()
                html shouldNotContain "<script>alert"
                html shouldNotContain "<img"
            }
            browser.get("/dashboard/issues/$key").bodyAsText() shouldContain "D &lt;script&gt;"
        }
    }

    "the project page names the task an agent would get, and why" {
        dashboardServer {
            val project = project()
            val first = story(project, "Lay the pipes")
            story(project, "Open the tap") {
                it.copy(priority = Priority.URGENT, blockedBy = listOf(first.id))
            }
            val page = browser.get("/dashboard/projects/ALPHA").bodyAsText()
            page shouldContain "Why: urgent because ALPHA-2 is waiting for it."
            page shouldContain "ALPHA-1 Lay the pipes"
            page shouldContain "Waits for ALPHA-1"
            page shouldContain "0 of 2 tasks done"
        }
    }

    "the project page says when nothing is ready, and what each task waits for" {
        dashboardServer {
            val project = project()
            val only = story(project, "Order parts")
            asAgent { issues.blockIssue(only.id, "the shop is closed") }
            val page = browser.get("/dashboard/projects/ALPHA").bodyAsText()
            page shouldContain "Nothing is ready to start."
            page shouldContain "Marked blocked: the shop is closed"
        }
    }

    "looking at the project page claims nothing" {
        dashboardServer {
            val issue = story(project(), "Untouched")
            browser.get("/dashboard/projects/ALPHA").status shouldBe HttpStatusCode.OK
            val board = issues.board()
            board.graph.byId.getValue(issue.id).claimedBy shouldBe null
        }
    }

    "a card moves, and the task is then held by the user" {
        dashboardServer {
            val project = project()
            val issue = story(project, "Paint")
            val moved = submit(
                "/dashboard/projects/ALPHA/board",
                "issue" to "ALPHA-1", "from" to "backlog", "status" to "in_progress"
            )
            moved.status shouldBe HttpStatusCode.Found
            moved.headers[HttpHeaders.Location] shouldBe "/dashboard/projects/${project.id.value}/board"
            status(issue.id.value) shouldBe IssueStatus.IN_PROGRESS
            browser.get("/dashboard/projects/ALPHA").bodyAsText() shouldContain "You started this here"
        }
    }

    "a move the rules forbid leaves the card and says why" {
        dashboardServer {
            val project = project()
            val first = story(project, "Foundation")
            val second = story(project, "Roof") { it.copy(blockedBy = listOf(first.id)) }
            for (htmx in listOf(false, true)) {
                val refused = submit(
                    "/dashboard/projects/ALPHA/board",
                    "issue" to "ALPHA-2", "from" to "backlog", "status" to "in_progress", htmx = htmx
                )
                refused.status shouldBe HttpStatusCode.Conflict
                val answer = refused.bodyAsText()
                answer shouldContain "Cannot start ALPHA-2: blockers are open: ALPHA-1."
                answer shouldNotContain "force"
                answer shouldContain "ALPHA-2 Roof"
            }
            status(second.id.value) shouldBe IssueStatus.BACKLOG
        }
    }

    "a task an agent is working on cannot be moved from under it, by page or by API" {
        dashboardServer {
            val issue = story(project(), "Theirs")
            // The first request ends the claims of sessions that have no live process behind them.
            browser.get("/dashboard")
            asAgent { issues.startIssue(issue.id) }

            for (path in listOf("/dashboard/issues/ALPHA-1", "/dashboard/projects/ALPHA/board")) {
                val refused = submit(path, "issue" to "ALPHA-1", "from" to "in_progress", "status" to "canceled")
                refused.status shouldBe HttpStatusCode.Conflict
                val answer = refused.bodyAsText()
                answer shouldContain "another session is working on it"
                answer shouldContain "Why are you taking it over?"
                answer shouldContain "aria-describedby=\"notice-text\""
                answer shouldContain "<p id=\"notice-text\">Cannot"
                answer shouldContain "Take it over"
            }
            val path = "/api/v1/projects/${issue.projectId!!.value}/issues/${issue.id.value}/status"
            suspend fun api(body: String) = browser.post(path) {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "http://localhost")
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val refused = api("""{"status":"CANCELED"}""")
            refused.status.value shouldBeIn listOf(400, 409, 422)
            refused.bodyAsText() shouldContain "force=true with a reason"
            status(issue.id.value) shouldBe IssueStatus.IN_PROGRESS

            api("""{"status":"CANCELED","force":true,"reason":"abandoned"}""").status shouldBe HttpStatusCode.OK
            status(issue.id.value) shouldBe IssueStatus.CANCELED
        }
    }

    "a person takes a held task over from the board by saying why" {
        dashboardServer {
            val issue = story(project(), "Theirs")
            browser.get("/dashboard")
            asAgent { issues.startIssue(issue.id) }
            val move = arrayOf("issue" to issue.id.value, "from" to "in_progress", "status" to "todo")

            for (htmx in listOf(false, true)) {
                val refused = submit("/dashboard/projects/ALPHA/board", *move, htmx = htmx).bodyAsText()
                refused shouldContain "another session is working on it"
                refused shouldContain "name=\"force\" value=\"true\""
                refused shouldContain "name=\"status\" value=\"todo\""
            }
            val blank = submit("/dashboard/projects/ALPHA/board", *move, "force" to "true", "reason" to "  ")
            blank.status shouldBe HttpStatusCode.Conflict
            blank.bodyAsText() shouldContain "Take it over"
            status(issue.id.value) shouldBe IssueStatus.IN_PROGRESS

            val taken = submit(
                "/dashboard/projects/ALPHA/board", *move, "force" to "true", "reason" to "I will do this myself"
            )
            taken.status shouldBe HttpStatusCode.Found
            status(issue.id.value) shouldBe IssueStatus.TODO
            issues.board().graph.byId.getValue(issue.id).description!! shouldContain "I will do this myself"
        }
    }

    "taking over does not get a person past open blockers" {
        dashboardServer {
            val project = project()
            val first = story(project, "Foundation")
            val second = story(project, "Roof")
            browser.get("/dashboard")
            asAgent {
                issues.startIssue(second.id)
                issues.blockIssue(second.id, "waiting for tiles")
            }
            val move = arrayOf("issue" to second.id.value, "from" to "in_progress", "status" to "done")

            val refused = submit("/dashboard/projects/ALPHA/board", *move, "force" to "true", "reason" to "mine now")

            refused.status shouldBe HttpStatusCode.Conflict
            val answer = refused.bodyAsText()
            answer shouldContain "it is marked blocked: waiting for tiles"
            answer shouldNotContain "Take it over"
            status(second.id.value) shouldBe IssueStatus.IN_PROGRESS
            status(first.id.value) shouldBe IssueStatus.BACKLOG
        }
    }

    "a restart ends what agents without a process held, and leaves what a person started for its 30 minutes" {
        val database = inMemoryDatabase()
        val folder = Files.createTempDirectory("ct-restart")
        dashboardServer(database, folder) {
            val project = project()
            story(project, "Mine")
            val theirs = story(project, "Theirs")
            browser.get("/dashboard")
            submit("/dashboard/projects/ALPHA/board", "issue" to "ALPHA-1", "from" to "backlog", "status" to "in_progress")
                .status shouldBe HttpStatusCode.Found
            asAgent { issues.startIssue(theirs.id) }
        }
        dashboardServer(database, folder) {
            browser.get("/dashboard/issues/ALPHA-1").bodyAsText() shouldContain "You, from this dashboard"
            browser.get("/dashboard/issues/ALPHA-2").bodyAsText() shouldContain "Nobody now"
            val mine = issues.board().graph.byId.values.single { it.title == "Mine" }.id
            asAgent("agent-2") { runCatching { issues.completeIssue(mine) } }
                .exceptionOrNull()!!.message!! shouldContain "Cannot complete ALPHA-1: started on the dashboard (just now)"

            transaction(Database.connect(database)) {
                exec("UPDATE issues SET claimed_at = DATEADD('MINUTE', -30, claimed_at) WHERE title = 'Mine'")
            }
            asAgent("agent-2") { issues.completeIssue(mine) }
        }
    }

    "a person starts a task on the board, and their agent is told how to finish it" {
        dashboardServer {
            val issue = story(project(), "Mine")
            submit("/dashboard/projects/ALPHA/board", "issue" to "ALPHA-1", "from" to "backlog", "status" to "in_progress")
                .status shouldBe HttpStatusCode.Found

            val refusal = asAgent { runCatching { issues.completeIssue(issue.id) }.exceptionOrNull()!!.message!! }

            refusal shouldContain "Cannot complete ALPHA-1: started on the dashboard"
            refusal shouldNotContain "another session"
            refusal shouldContain "If the person you work for started it and wants this, pass force=true with a reason"
            asAgent { issues.completeIssue(issue.id, force = true, reason = "they asked me to finish it") }
            status(issue.id.value) shouldBe IssueStatus.DONE
        }
    }

    "a move from an out-of-date page is refused" {
        dashboardServer {
            val issue = story(project(), "Contested")
            asAgent { issues.startIssue(issue.id) }
            val late = submit(
                "/dashboard/issues/ALPHA-1", "from" to "backlog", "status" to "canceled"
            )
            late.status shouldBe HttpStatusCode.Conflict
            late.bodyAsText() shouldContain "ALPHA-1 was not changed: it moved to in progress in the meantime."
            status(issue.id.value) shouldBe IssueStatus.IN_PROGRESS
        }
    }

    "moving a task that was deleted meanwhile is a readable 404" {
        dashboardServer {
            val issue = story(project(), "Going")
            asAgent { issues.deleteIssue(issue.id) }
            val late = submit("/dashboard/issues/${issue.id.value}", "from" to "backlog", "status" to "done")
            late.status shouldBe HttpStatusCode.NotFound
            late.bodyAsText() shouldContain "Back to your projects"
        }
    }

    "another site cannot move a card" {
        dashboardServer {
            val issue = story(project(), "Safe")
            for (origin in listOf(null, "null", "https://evil.example")) {
                val forged = browser.post("/dashboard/issues/ALPHA-1") {
                    header(HttpHeaders.Host, "localhost")
                    origin?.let { header(HttpHeaders.Origin, it) }
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("from=backlog&status=done")
                }
                forged.status shouldBe HttpStatusCode.Forbidden
            }
            status(issue.id.value) shouldBe IssueStatus.BACKLOG
        }
    }

    "an open board hears of an agent's change, and only of changes" {
        dashboardServer {
            val issue = story(project(), "Watched")
            val live = browser.get("/dashboard/projects/ALPHA/board").liveAddress()

            val quiet = browser.get(live) { header("HX-Request", "true") }
            quiet.status shouldBe HttpStatusCode.NoContent

            asAgent { issues.startIssue(issue.id) }
            val news = browser.get(live) { header("HX-Request", "true") }
            news.status shouldBe HttpStatusCode.OK
            news.bodyAsText() shouldContain "ALPHA-1-in_review"
            news.bodyAsText() shouldNotContain "ALPHA-1-in_progress"
            news.bodyAsText() shouldNotContain "<html"
        }
    }

    "the issue page shows what blocks it and what it blocks" {
        dashboardServer {
            val project = project()
            val a = story(project, "Alpha step")
            val b = story(project, "Beta step") { it.copy(blockedBy = listOf(a.id)) }
            story(project, "Gamma step") { it.copy(blockedBy = listOf(b.id)) }
            val page = browser.get("/dashboard/issues/ALPHA-2").bodyAsText()
            page.substringAfter("Blocked by").substringBefore("Blocks") shouldContain "ALPHA-1 Alpha step"
            page.substringAfter("Blocks") shouldContain "ALPHA-3 Gamma step"
        }
    }

    "what does not exist is a readable 404" {
        dashboardServer {
            for (path in listOf(
                "/dashboard/projects/NOPE", "/dashboard/issues/NOPE-1",
                "/dashboard/projects/00000000-0000-0000-0000-000000000000/issues", "/dashboard/issues/not%20a%20key"
            )) {
                val missing = browser.get(path)
                missing.status shouldBe HttpStatusCode.NotFound
                missing.bodyAsText() shouldContain "Back to your projects"
            }
        }
    }
})
