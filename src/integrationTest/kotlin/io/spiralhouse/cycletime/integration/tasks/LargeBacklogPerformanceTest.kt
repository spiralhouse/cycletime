package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.application.services.IssueFilter
import kotlin.system.measureTimeMillis

class LargeBacklogPerformanceTest : StringSpec({
    "next task and a filtered list stay under 100 ms at 5,000 issues" {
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

        // The first rounds warm the JIT; the median of the rest is what a session sees.
        suspend fun median(block: suspend () -> Unit): Long {
            repeat(5) { block() }
            return (1..11).map { measureTimeMillis { block() } }.sorted()[5]
        }
        val next = median { agent.inContext { h.nextTasks.next(projectId, claim = true) } }
        val list = median {
            agent.inContext {
                h.issueService.search(IssueFilter(projectId = projectId, readyOnly = true), 25, null)
                    .issues.size shouldBe 25
            }
        }
        println("5,000 issues: next task ${next} ms, ready list ${list} ms (medians)")
        next shouldBeLessThan 100L
        list shouldBeLessThan 100L
        h.close()
    }
})
