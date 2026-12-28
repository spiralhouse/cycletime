package io.spiralhouse.cycletime.integration.tasks

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.infrastructure.database.CoreMigrations
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

class CoreMigrationsTest : StringSpec({
    "a database from the earlier version gets keys, numbers and one kind of blocker, once" {
        val database = Database.connect(
            "jdbc:h2:mem:old_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver"
        )
        val at = "TIMESTAMP '2025-01-01 00:00:00'"
        transaction(database) {
            listOf(
                "CREATE TABLE projects (id VARCHAR(100) PRIMARY KEY, name VARCHAR(255) NOT NULL, " +
                    "description TEXT, status VARCHAR(50) DEFAULT 'active' NOT NULL, " +
                    "created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, deleted_at TIMESTAMP)",
                "CREATE TABLE issues (id VARCHAR(100) PRIMARY KEY, project_id VARCHAR(100), " +
                    "parent_id VARCHAR(100), title VARCHAR(255) NOT NULL, description TEXT, " +
                    "issue_type VARCHAR(20) NOT NULL, status VARCHAR(50) NOT NULL, priority INT DEFAULT 0 NOT NULL, " +
                    "estimate INT, assignee_id VARCHAR(100), created_at TIMESTAMP NOT NULL, " +
                    "updated_at TIMESTAMP NOT NULL, deleted_at TIMESTAMP)",
                "CREATE TABLE issue_dependencies (id VARCHAR(100) PRIMARY KEY, blocker_id VARCHAR(100) NOT NULL, " +
                    "blocked_id VARCHAR(100) NOT NULL, dependency_type VARCHAR(50) NOT NULL, " +
                    "created_at TIMESTAMP NOT NULL)",
                "INSERT INTO projects (id, name, created_at, updated_at) VALUES ('p', 'Old App', $at, $at)",
                "INSERT INTO issues (id, project_id, title, issue_type, status, created_at, updated_at) " +
                    "VALUES ('i1', 'p', 'one', 'STORY', 'TODO', $at, $at)",
                "INSERT INTO issues (id, project_id, title, issue_type, status, created_at, updated_at) " +
                    "VALUES ('i2', 'p', 'two', 'STORY', 'TODO', $at, $at)",
                "INSERT INTO issue_dependencies VALUES ('d1', 'i1', 'i2', 'depends', $at)"
            ).forEach { exec(it) }
        }

        repeat(2) { transaction(database) { CoreMigrations.run(this) } }

        fun column(sql: String) = transaction(database) {
            buildList { exec(sql) { rows -> while (rows.next()) add(rows.getString(1)) } }
        }
        column("SELECT project_key FROM projects") shouldContainExactly listOf("OA")
        column("SELECT issue_number FROM issues ORDER BY id") shouldContainExactly listOf("1", "2")
        column("SELECT dependency_type FROM issue_dependencies") shouldContainExactly listOf("blocks")
        column("SELECT next_issue_number FROM projects").single() shouldBe "3"
        TransactionManager.closeAndUnregister(database)
    }
})
