package io.spiralhouse.cycletime.infrastructure.database

import io.spiralhouse.cycletime.application.services.ProjectKeys
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update

/**
 * Brings a database from an earlier version up to the current task model. Safe to run any
 * number of times; [run] is the entry point for the migration runner (migration 10).
 */
object CoreMigrations {

    fun run(transaction: Transaction) {
        with(transaction) {
            SchemaUtils.createMissingTablesAndColumns(
                ProjectsTable,
                IssuesTable,
                IssueDependenciesTable,
                IssueLabelsTable,
                WorkspacesTable,
                ClientSessionsTable
            )
        }
        assignProjectKeys()
        assignIssueNumbers()
        unifyDependencyKinds()
        finishParentsOfFinishedWork()
    }

    private fun assignProjectKeys() {
        val projects = ProjectsTable.selectAll()
            .orderBy(ProjectsTable.createdAt to SortOrder.ASC, ProjectsTable.id to SortOrder.ASC)
            .toList()
        val taken = projects.mapNotNull { it[ProjectsTable.key] }.toMutableSet()
        projects.filter { it[ProjectsTable.key] == null }.forEach { project ->
            val derived = ProjectKeys.derive(project[ProjectsTable.name], taken)
            taken.add(derived)
            ProjectsTable.update({ ProjectsTable.id eq project[ProjectsTable.id] }) { it[key] = derived }
        }
    }

    /** Numbers unnumbered issues in creation order, after any that already have a number. */
    private fun assignIssueNumbers() {
        ProjectsTable.selectAll().toList().forEach { project ->
            val projectId = project[ProjectsTable.id].value
            val issues = IssuesTable.selectAll()
                .where { IssuesTable.projectId eq projectId }
                .orderBy(IssuesTable.createdAt to SortOrder.ASC, IssuesTable.id to SortOrder.ASC)
                .toList()
            var next = maxOf(
                project[ProjectsTable.nextIssueNumber],
                (issues.mapNotNull { it[IssuesTable.number] }.maxOrNull() ?: 0) + 1
            )
            issues.filter { it[IssuesTable.number] == null }.forEach { issue ->
                IssuesTable.update({ IssuesTable.id eq issue[IssuesTable.id] }) { it[number] = next }
                next++
            }
            ProjectsTable.update({ ProjectsTable.id eq projectId }) { it[nextIssueNumber] = next }
        }
    }

    /** "depends" and "blocks" rows always meant the same thing: blocked_id waits for blocker_id. */
    private fun unifyDependencyKinds() {
        IssueDependenciesTable.update({ IssueDependenciesTable.dependencyType neq "blocks" }) {
            it[dependencyType] = "blocks"
        }
    }

    /** A parent whose subtasks are all finished is done, or its dependents would wait for ever. */
    private fun finishParentsOfFinishedWork() {
        val finished = setOf("DONE", "CANCELED", "CANCELLED")
        do {
            val rows = IssuesTable.selectAll().where { IssuesTable.deletedAt.isNull() }.toList()
            val byParent = rows.groupBy { it[IssuesTable.parentId] }
            val stale = rows.filter { parent ->
                val children = byParent[parent[IssuesTable.id].value]
                children != null &&
                    parent[IssuesTable.status].uppercase() !in finished &&
                    children.all { it[IssuesTable.status].uppercase() in finished } &&
                    children.any { it[IssuesTable.status].uppercase() == "DONE" }
            }
            stale.forEach { parent ->
                IssuesTable.update({ IssuesTable.id eq parent[IssuesTable.id] }) { it[status] = "DONE" }
            }
        } while (stale.isNotEmpty())
    }
}
