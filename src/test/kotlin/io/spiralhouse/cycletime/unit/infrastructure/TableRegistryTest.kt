package io.spiralhouse.cycletime.unit.infrastructure

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.infrastructure.database.*
import io.spiralhouse.cycletime.test.utils.createProductSchema
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

/**
 * Unit tests for TableRegistry to ensure compile-time safety.
 *
 * These tests verify that:
 * 1. All tables are registered
 * 2. Tables are in correct dependency order
 * 3. No duplicate tables exist
 */
class TableRegistryTest : StringSpec({

    "should contain every table the migrations create, and no other" {
        val database = Database.connect(
            "jdbc:h2:mem:registry_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
            driver = "org.h2.Driver"
        )
        val created = transaction(database) {
            createProductSchema()
            exec("SELECT LOWER(table_name) FROM information_schema.tables WHERE LOWER(table_schema) = 'public'") {
                buildSet { while (it.next()) add(it.getString(1)) }
            }
        }
        TransactionManager.closeAndUnregister(database)

        TableRegistry.ALL_TABLES.map { it.tableName.lowercase() }.sorted() shouldBe created!!.sorted()
    }

    "should maintain correct dependency order" {
        val tables = TableRegistry.ALL_TABLES
        val tableNames = tables.map { it.tableName }

        // ProjectsTable should come before tables that reference it
        val projectsIndex = tableNames.indexOf("projects")
        val issuesIndex = tableNames.indexOf("issues")
        val sessionStatesIndex = tableNames.indexOf("session_states")

        (projectsIndex < issuesIndex) shouldBe true
        (projectsIndex < sessionStatesIndex) shouldBe true

        // IssuesTable should come before tables that reference it
        val issueDependenciesIndex = tableNames.indexOf("issue_dependencies")
        val issueLabelsIndex = tableNames.indexOf("issue_labels")

        (issuesIndex < issueDependenciesIndex) shouldBe true
        (issuesIndex < issueLabelsIndex) shouldBe true

        // WorkflowsTable has no dependencies, can be anywhere
        tableNames shouldContain "workflows"
    }

    "should validate with no duplicates" {
        // This should not throw
        TableRegistry.validate()
    }

    "should include WorkflowsTable in registry" {
        // Specific test to ensure the fix for SPI-624 is maintained
        val tableNames = TableRegistry.ALL_TABLES.map { it.tableName }
        tableNames shouldContain "workflows"

        // Verify WorkflowsTable is actually in the list
        TableRegistry.ALL_TABLES.any { it === WorkflowsTable } shouldBe true
    }
})