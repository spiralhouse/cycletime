package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.plainSessionName
import io.spiralhouse.cycletime.infrastructure.database.DatabaseBackups
import io.spiralhouse.cycletime.infrastructure.database.TaskTakeoversTable
import org.h2.jdbcx.JdbcDataSource
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.statements.StatementType
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import kotlin.time.Duration.Companion.days

/** What is noted about a task moved between sessions goes with the session and with the task. */
class TakeoverRecordsTest : StringSpec({
    lateinit var h: ToolHarness

    fun plain(name: String) = h.Agent(plainSessionName(Principal.local, name))
    fun records(database: Database = h.database) =
        transaction(database) { TaskTakeoversTable.selectAll().count() }

    /** APP-1 is started by one session and taken over by the next. */
    suspend fun takeOver(): ToolHarness.Agent {
        plain("old").call("issue_start_issue", "id" to "APP-1")
        return plain("new").apply { call("issue_start_issue", "id" to "APP-1") }
    }

    beforeEach {
        h = ToolHarness()
        h.plan(h.Agent("bridge"), "first")
    }
    afterEach { h.close() }

    "it is forgotten with the session it was taken from" {
        takeOver()
        records() shouldBe 1

        h.workspaces.forgetSilentSessions(1.days)
        records() shouldBe 1

        h.time.advance(8.days)
        h.workspaces.forgetSilentSessions(7.days)

        records() shouldBe 0
    }

    "it goes when the task is purged" {
        val new = takeOver()
        val id = new.inContext { h.issueService.resolveId("APP-1") }

        h.issues.softDelete(id)
        h.issues.purge(id)

        records() shouldBe 0
    }

    "a backup carries it" {
        takeOver()
        val directory = Files.createTempDirectory("takeovers")
        val file = directory.resolve("source")
        val source = JdbcDataSource().apply { setURL("jdbc:h2:file:$file;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE") }
        source.connection.use { target ->
            transaction(h.database) {
                exec("SCRIPT", explicitStatementType = StatementType.SELECT) { rows ->
                    while (rows.next()) target.createStatement().use { it.execute(rows.getString(1)) }
                }
            }
        }
        val backup = directory.resolve("backup.zip")

        DatabaseBackups.write(source, backup)
        DatabaseBackups.extract(backup, directory.resolve("restored.mv.db"), Long.MAX_VALUE)

        val restored = Database.connect(
            "jdbc:h2:file:${directory.resolve("restored")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
            driver = "org.h2.Driver"
        )
        records(restored) shouldBe 1
    }
})
