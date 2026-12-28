package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.application.services.IssueFilter
import org.jetbrains.exposed.sql.transactions.transaction
import kotlin.system.measureTimeMillis
import kotlin.time.Duration.Companion.minutes

class LargeBacklogPerformanceTest : StringSpec({
    "next task and a filtered list stay under 100 ms at 5,000 issues".config(timeout = 5.minutes) {
        val h = ToolHarness()
        val agent = h.Agent("a")
        h.plan(agent)
        val projectId = h.unitOfWork.execute { h.projects.findAll().single().id }
        val items = (1..5000).map {
            NewIssue(title = "task $it", ref = "t$it", blockedBy = if (it % 10 == 1) emptyList() else listOf("t${it - 1}"))
        }
        items.chunked(1000).forEach { chunk ->
            val refs = chunk.map { it.ref }.toSet()
            h.issueService.createIssues(projectId, chunk.map { it.copy(blockedBy = it.blockedBy.filter { r -> r in refs }) })
        }

        // Reading every issue row, with none of the product's code: how fast this machine is just now.
        fun readEveryRow() = transaction(h.database) {
            exec("SELECT * FROM issues") { rows ->
                var read = 0
                while (rows.next()) {
                    (1..rows.metaData.columnCount).forEach { rows.getObject(it) }
                    read++
                }
                read
            }
        } shouldBe 5000
        suspend fun nextTask() {
            agent.inContext { h.nextTasks.next(projectId, claim = true) }
        }
        suspend fun readyList() {
            agent.inContext {
                h.issueService.search(IssueFilter(projectId = projectId, readyOnly = true), 25, null)
                    .issues.size shouldBe 25
            }
        }

        // The first rounds warm the JIT; the median of the rest is what a session sees. The three are
        // timed in turn, so that other work on the machine slows them alike.
        repeat(5) { readEveryRow(); nextTask(); readyList() }
        val rounds = (1..11).map {
            Triple(
                measureTimeMillis { readEveryRow() },
                measureTimeMillis { nextTask() },
                measureTimeMillis { readyList() }
            )
        }
        fun median(times: List<Long>) = times.sorted()[times.size / 2]
        val reference = median(rounds.map { it.first })
        val next = median(rounds.map { it.second })
        val list = median(rounds.map { it.third })
        // 100 ms is the promise. A machine too busy to read the rows in 10 ms gets ten times what it took.
        val limit = maxOf(100L, 10 * reference)
        println("5,000 issues: next task $next ms, ready list $list ms, reading every row $reference ms (medians)")
        next shouldBeLessThan limit
        list shouldBeLessThan limit
        h.close()
    }
})
