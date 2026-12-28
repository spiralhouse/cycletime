package io.spiralhouse.cycletime.integration.concurrency

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.integration.tasks.ToolHarness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.SQLException

/** Makes every unit of work fail once as a collision does, after it has done all it does. */
private class CollidingUnitOfWork(database: Database) : UnitOfWork {
    private val real = ExposedUnitOfWork(database)
    var collide = false
    var collisions = 0

    override suspend fun <T> execute(block: suspend () -> T): T {
        var attempts = 0
        return real.execute {
            val result = block()
            if (collide && attempts++ == 0) {
                collisions++
                throw SQLException("Deadlock detected", "40001")
            }
            result
        }
    }
}

/** A day's writing calls, and everything they left in the database. */
private suspend fun work(h: ToolHarness): List<String> {
    val agent = h.Agent("a")
    val answers = mutableListOf<String>()
    suspend fun call(name: String, vararg args: Pair<String, Any?>) {
        answers += "$name ${args.toList()} -> ${agent.tryCall(name, *args).map { "ok" }.getOrElse { it.message.orEmpty() }}"
    }
    call("project_create_project", "name" to "App", "key" to "APP")
    call("issue_create_issue", "title" to "one")
    call(
        "issue_create_issue_hierarchy",
        "items" to listOf(
            mapOf("ref" to "s", "title" to "story"),
            mapOf("title" to "first sub", "parent" to "s"),
            mapOf("title" to "second sub", "parent" to "s")
        )
    )
    call("session_get_next_task")
    call("issue_start_issue", "id" to "APP-1")
    call("issue_complete_issue", "id" to "APP-1")
    call("issue_block_issue", "id" to "APP-3", "reason" to "waiting")
    call("issue_unblock_issue", "id" to "APP-3")
    call("issue_set_priority", "id" to "APP-4", "priority" to "high")
    call("issue_update_issue", "id" to "APP-4", "title" to "renamed")
    call("issue_delete_issue", "id" to "APP-4")
    call("issue_restore_issue", "id" to "APP-4")
    call("session_get_next_task")
    call("project_update_project", "project" to "APP", "name" to "Renamed")
    call("project_delete_project", "project" to "APP")
    call("project_restore_project", "project" to "APP")
    call("project_link_folder", "project" to "APP")

    return answers + transaction(h.database) {
        listOf(
            "SELECT name, status, deleted_at IS NULL FROM projects ORDER BY name",
            "SELECT issue_number, title, status, priority, claimed_by, blocked_reason, deleted_at IS NULL " +
                "FROM issues ORDER BY issue_number",
            "SELECT path FROM workspaces ORDER BY path",
            "SELECT COUNT(*) FROM issue_dependencies",
            "SELECT COUNT(*) FROM audit_logs"
        ).flatMap { query ->
            exec(query) { rows ->
                buildList {
                    while (rows.next()) {
                        add((1..rows.metaData.columnCount).joinToString("|") { rows.getString(it).orEmpty() })
                    }
                }
            }.orEmpty()
        }
    }
}

class CollidingCallsTest : StringSpec({
    "a call that collides and is run again has its effect exactly once" {
        val undisturbed = ToolHarness()
        lateinit var colliding: CollidingUnitOfWork
        val disturbed = ToolHarness(unitOfWorkFor = { CollidingUnitOfWork(it).also { made -> colliding = made } })
        colliding.collide = true

        try {
            work(disturbed) shouldBe work(undisturbed)
            (colliding.collisions > 17) shouldBe true
        } finally {
            disturbed.close()
            undisturbed.close()
        }
    }

    "work that is run again reads afresh, so another writer's change is kept" {
        ProductDatabase().use { db ->
            val time = MockTimeProvider()
            val projects = ExposedProjectRepository(time, db.database)
            val shared = Project.create("shared", "start", time)
            projects.save(shared)
            val unitOfWork = ExposedUnitOfWork(db.database)
            // Its own scope, so that the other writer does not join this transaction
            val elsewhere = CoroutineScope(Dispatchers.IO)
            var runs = 0

            unitOfWork.execute {
                val mine = projects.findById(shared.id)!!
                if (runs++ == 0) {
                    elsewhere.async {
                        unitOfWork.execute {
                            val theirs = projects.findById(shared.id)!!
                            theirs.updateDescription("${theirs.description} theirs")
                            projects.save(theirs)
                        }
                    }.await()
                }
                mine.updateDescription("${mine.description} mine")
                projects.save(mine)
            }

            projects.findById(shared.id)!!.description shouldBe "start theirs mine"
            runs shouldBe 2
        }
    }
})
