package io.spiralhouse.cycletime.integration.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.IssueSort
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import kotlin.system.measureTimeMillis

private val TITLE = Regex("""id="open-ALPHA-(\d+)"""")

private fun numbers(html: String): List<Int> = TITLE.findAll(html).map { it.groupValues[1].toInt() }.toList()

/** The interface's own default methods, which define what the database queries must return. */
private class PlainIssues(private val inner: IssueRepository) : IssueRepository by inner {
    override suspend fun page(query: IssueQuery) = super<IssueRepository>.page(query)
}

class DashboardPagingTest : StringSpec({

    "5,000 issues come a page at a time, with the true total" {
        dashboardServer {
            val project = project()
            asAgent { issues.createIssues(project.id, (1..5_000).map { NewIssue("Item $it") }) }
            val list = "/dashboard/projects/ALPHA/issues"

            val first = browser.get(list).bodyAsText()
            numbers(first) shouldContainExactly (1..50).toList()
            first shouldContain "1 to 50 of 5000 issues"

            val last = browser.get("$list?size=200&page=25")
            numbers(last.bodyAsText()) shouldContainExactly (4_801..5_000).toList()
            last.bodyAsText() shouldNotContain ">Next<"
            last.headers.getAll(HttpHeaders.SetCookie).orEmpty().any { it.startsWith("ct_page_size=200;") } shouldBe true

            // The chosen length is remembered, and a page past the end shows the last one.
            val beyond = browser.get("$list?page=99999") { header(HttpHeaders.Cookie, "ct_page_size=25") }
            numbers(beyond.bodyAsText()) shouldContainExactly (4_976..5_000).toList()

            numbers(browser.get("$list?q=ALPHA-4321").bodyAsText()) shouldContainExactly listOf(4_321)

            val board = browser.get("/dashboard/projects/ALPHA/board").bodyAsText()
            numbers(board) shouldHaveSize 50
            board shouldContain "4950 more in the list"

            // Generous: this guards against loading every issue once per row, not against slow machines.
            measureTimeMillis { browser.get("$list?page=60").status shouldBe HttpStatusCode.OK } shouldBeLessThan 2_000
        }
    }

    "nonsense in the address shows the first page instead of failing" {
        dashboardServer {
            story(project(), "Only")
            val odd = "page=-3&size=7&status=nope&type=&priority=x&sort=y&label=&q=%20"
            val page = browser.get("/dashboard/projects/ALPHA/issues?$odd")
            page.status shouldBe HttpStatusCode.OK
            numbers(page.bodyAsText()) shouldContainExactly listOf(1)
        }
    }

    "the database query finds exactly what the plain definition finds" {
        dashboardServer {
            val project = project()
            val other = project("Beta", "BETA")
            story(other, "Elsewhere 100% done")
            val titles = listOf("Fix 100% CPU", "fix_under score", "Back\\slash", "Plain", "Quote's end", "Fix later")
            val made = titles.mapIndexed { index, title ->
                story(project, title) {
                    it.copy(
                        priority = Priority.entries[index % 5],
                        labels = if (index % 2 == 0) listOf("Bug", "ui") else listOf("docs"),
                        position = if (index == 4) 1 else null,
                        description = if (index == 3) "mentions FIX" else null
                    )
                }
            }
            asAgent {
                issues.startIssue(made[1].id)
                issues.deleteIssue(made[5].id)
            }
            val database: ExposedIssueRepository by application.dependencies
            val unit: ExposedUnitOfWork by application.dependencies
            val base = IssueQuery(project.id)
            val texts = listOf("fix", "100%", "_", "\\", "'", "ALPHA-3", "3", "nothing")
            val queries = IssueSort.entries.map { base.copy(sort = it) } +
                texts.map { base.copy(text = it) } +
                IssueStatus.entries.map { base.copy(status = it) } +
                Priority.entries.map { base.copy(priority = it) } +
                IssueType.entries.map { base.copy(type = it) } +
                listOf(base.copy(label = "bug"), base.copy(label = "DOCS", text = "fix"), base.copy(offset = 2, limit = 2))
            asAgent {
                for (query in queries) {
                    val (fast, plain) = unit.execute { database.page(query) to PlainIssues(database).page(query) }
                    fast.items.map { it.title } shouldContainExactly plain.items.map { it.title }
                    fast.total shouldBe plain.total
                }
                unit.execute { database.page(base.copy(text = "100%")) }.items.map { it.title } shouldContainExactly
                    listOf("Fix 100% CPU")
                unit.execute { database.labels(project.id) } shouldContainExactly listOf("Bug", "docs", "ui")
            }
        }
    }

    "projects come a page at a time, by name, and can be searched" {
        dashboardServer {
            (1..60).forEach { project("Project %02d".format(it), "P$it") }
            val page = browser.get("/dashboard?size=25&page=3").bodyAsText()
            page shouldContain "51 to 60 of 60 projects"
            page shouldContain "Project 51"
            page shouldNotContain "Project 50<"
            val found = browser.get("/dashboard?q=project+07").bodyAsText()
            found shouldContain "Project 07"
            found shouldContain "1 project"
        }
    }

    "progress counts tasks, not the issues that only group them" {
        dashboardServer {
            val project = project()
            asAgent {
                issues.createIssues(
                    project.id,
                    listOf(
                        NewIssue("Group", ref = "g"), NewIssue("One", parent = "g"), NewIssue("Two", parent = "g"),
                        NewIssue("Three", parent = "g")
                    )
                )
                issues.completeIssue(issues.resolveId("ALPHA-2"))
                issues.updateIssue(
                    io.spiralhouse.cycletime.application.commands.UpdateIssueCommand(
                        issues.resolveId("ALPHA-3"), status = IssueStatus.CANCELED
                    )
                )
            }
            browser.get("/dashboard").bodyAsText() shouldContain "1 of 3 tasks done, 1 canceled"
            browser.get("/dashboard/projects/ALPHA").bodyAsText() shouldContain "2 of 3 tasks finished"
        }
    }
})
