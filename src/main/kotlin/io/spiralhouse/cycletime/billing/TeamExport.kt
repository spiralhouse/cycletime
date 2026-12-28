package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.TeamsTable
import io.spiralhouse.cycletime.infrastructure.database.IssueDependenciesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import java.io.Writer
import java.nio.file.Path
import kotlin.io.path.bufferedWriter
import org.jetbrains.exposed.sql.ResultRow
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
    /**
     * Writes the export to [file] a few hundred rows at a time, so that its size never has to fit
     * in memory. A transaction that is run again starts the file again.
     */
    suspend fun export(actorId: String, teamId: String, file: Path): Unit = store.tx {
        AccountService.requireRole(actorId, teamId)
        val team = TeamsTable.selectAll().where { TeamsTable.id eq teamId }.single()[TeamsTable.name]
        val projectIds = ProjectsTable.select(ProjectsTable.id).where { ProjectsTable.teamId eq teamId }
            .map { it[ProjectsTable.id].value }
        val issueIds = IssuesTable.select(IssuesTable.id).where { IssuesTable.projectId inList projectIds }
            .orderBy(IssuesTable.id)
            .map { it[IssuesTable.id].value }
        file.bufferedWriter().use { out ->
            out.write("{\"team\":${JsonPrimitive(team)},\"exportedAt\":${JsonPrimitive(store.time.now().toString())}")
            out.array("projects", ProjectsTable, listOf(projectIds)) { ids ->
                ProjectsTable.selectAll().where { ProjectsTable.id inList ids }
            }
            out.array("issues", IssuesTable, issueIds.chunked(CHUNK)) { ids ->
                IssuesTable.selectAll().where { IssuesTable.id inList ids }
            }
            out.array("dependencies", IssueDependenciesTable, issueIds.chunked(CHUNK)) { ids ->
                IssueDependenciesTable.selectAll().where { IssueDependenciesTable.blockedId inList ids }
            }
            out.array("labels", IssueLabelsTable, issueIds.chunked(CHUNK)) { ids ->
                IssueLabelsTable.selectAll().where { IssueLabelsTable.issueId inList ids }
            }
            out.write("}")
        }
    }

    /** Every column, so that a column added later is exported without a change here. */
    private fun Writer.array(name: String, table: Table, chunks: List<List<String>>, read: (List<String>) -> Query) {
        write(",\"$name\":[")
        var first = true
        chunks.forEach { ids ->
            read(ids).forEach { row ->
                if (!first) write(",")
                first = false
                write(table.entry(row).toString())
            }
        }
        write("]")
    }

    private fun Table.entry(row: ResultRow) = JsonObject(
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

    private companion object {
        const val CHUNK = 200
    }
}
