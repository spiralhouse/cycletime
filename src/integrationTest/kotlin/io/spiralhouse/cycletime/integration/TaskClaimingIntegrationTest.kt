package io.spiralhouse.cycletime.integration

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.test.utils.PlanningToolsFixture
import kotlinx.coroutines.*
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random

private const val WORKERS = 50
private const val TASKS = 60

private fun updatedAt(issue: JsonObject) = Instant.parse(issue.getValue("updatedAt").jsonPrimitive.content)

/**
 * Many workers claiming from one plan at once, over a file based H2 database.
 */
class TaskClaimingIntegrationTest : StringSpec({

    lateinit var tools: PlanningToolsFixture
    lateinit var project: String
    val directory = Files.createTempDirectory("claiming").toFile()

    beforeEach {
        tools = PlanningToolsFixture.open(
            "jdbc:h2:file:${directory.resolve("db-${System.nanoTime()}")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        )
        project = tools.createProject()
    }

    afterEach { tools.close() }

    afterSpec { directory.deleteRecursively() }

    "50 workers asking at once never get the same task" {
        repeat(TASKS) { tools.createIssue(project, "task $it") }

        val claimed = coroutineScope {
            (1..WORKERS).map { worker ->
                async(Dispatchers.Default) { tools.claim(project, "worker-$worker")["task"]!!.jsonObject }
            }.awaitAll()
        }.map { it["id"]!!.jsonPrimitive.content }

        claimed.toSet() shouldHaveSize WORKERS
    }

    "50 workers drain a 60 task graph once each, never before its dependencies are DONE" {
        val random = Random(42)
        val dependencies = mutableMapOf<String, List<String>>()
        val ids = mutableListOf<String>()
        repeat(TASKS) { index ->
            val wanted = if (index < 5) emptyList() else ids.shuffled(random).take(random.nextInt(0, 4))
            val id = tools.createIssue(project, "task $index") {
                putJsonArray("dependencies") { wanted.forEach { add(it) } }
            }
            dependencies[id] = wanted
            ids.add(id)
        }

        val claims = ConcurrentLinkedQueue<String>()
        val tooEarly = ConcurrentLinkedQueue<String>()

        withTimeout(120_000) {
            coroutineScope {
                repeat(WORKERS) { worker ->
                    launch(Dispatchers.Default) {
                        while (true) {
                            val answer = tools.claim(project, "worker-$worker")
                            val task = answer["task"] as? JsonObject
                            if (task == null) {
                                if (answer["remaining"]!!.jsonPrimitive.int == 0) break
                                delay(10)
                                continue
                            }
                            val id = task["id"]!!.jsonPrimitive.content
                            claims.add(id)
                            val claimedAt = updatedAt(task)
                            // DONE is final, so a dependency's updatedAt is when it was finished
                            dependencies.getValue(id).forEach { dependency ->
                                val stored = tools.getIssue(dependency)
                                if (stored["status"]!!.jsonPrimitive.content != "DONE" || updatedAt(stored) > claimedAt) {
                                    tooEarly.add(id)
                                }
                            }
                            tools.setStatus(id, "IN_REVIEW")
                            tools.setStatus(id, "DONE")
                        }
                    }
                }
            }
        }

        tooEarly.shouldBeEmpty()
        claims.toList() shouldHaveSize TASKS
        claims.toSet() shouldHaveSize TASKS
    }

    "an update racing a claim does not release the claimed task" {
        repeat(20) { round ->
            val id = tools.createIssue(project, "task $round") { put("status", "TODO") }

            coroutineScope {
                launch(Dispatchers.Default) { tools.claim(project, "worker") }
                launch(Dispatchers.Default) {
                    tools.call("issue_update_issue") {
                        put("id", id)
                        put("title", "renamed $round")
                    }.getOrThrow()
                }
            }

            tools.getIssue(id)["status"]!!.jsonPrimitive.content shouldBe "IN_PROGRESS"
        }
    }

    "two updates racing to depend on each other cannot form a cycle" {
        repeat(20) { round ->
            val a = tools.createIssue(project, "a $round")
            val b = tools.createIssue(project, "b $round")

            val results = coroutineScope {
                listOf(a to b, b to a).map { (from, to) ->
                    async(Dispatchers.Default) {
                        tools.call("issue_update_issue") {
                            put("id", from)
                            putJsonArray("addDependencies") { add(to) }
                        }
                    }
                }.awaitAll()
            }

            (results.count { it.isSuccess } == 1).shouldBeTrue()
        }
    }
})
