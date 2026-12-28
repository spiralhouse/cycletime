package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.TeamsTable
import io.spiralhouse.cycletime.infrastructure.database.IssueDependenciesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.sql.Query
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.selectAll

/**
 * Everything a team stored, as JSON, including what was deleted and can still be restored. Any
 * member may download it, whether or not the team pays.
 */
class TeamExport(private val store: AccountsDb) {
    suspend fun export(actorId: String, teamId: String): JsonObject = store.tx {
        AccountService.requireRole(actorId, teamId)
        val projects = ProjectsTable.selectAll().where { ProjectsTable.teamId eq teamId }
        val projectIds = projects.map { it[ProjectsTable.id].value }
        val issues = IssuesTable.selectAll().where { IssuesTable.projectId inList projectIds }
        val issueIds = issues.map { it[IssuesTable.id].value }
        buildJsonObject {
            put("team", TeamsTable.selectAll().where { TeamsTable.id eq teamId }.single()[TeamsTable.name])
            put("exportedAt", store.time.now().toString())
            put("projects", ProjectsTable.rows(projects))
            put("issues", IssuesTable.rows(issues))
            put(
                "dependencies",
                IssueDependenciesTable.rows(
                    IssueDependenciesTable.selectAll().where { IssueDependenciesTable.blockedId inList issueIds }
                )
            )
            put(
                "labels",
                IssueLabelsTable.rows(IssueLabelsTable.selectAll().where { IssueLabelsTable.issueId inList issueIds })
            )
        }
    }

    /** Every column, so that a column added later is exported without a change here. */
    private fun Table.rows(query: Query) = JsonArray(
        query.map { row ->
            JsonObject(
                columns.associate { column ->
                    column.name to when (val value: Any? = row[column]) {
                        null -> JsonNull
                        is Number -> JsonPrimitive(value)
                        is Boolean -> JsonPrimitive(value)
                        is EntityID<*> -> JsonPrimitive(value.value.toString())
                        else -> JsonPrimitive(value.toString())
                    }
                }
            )
        }
    )
}
