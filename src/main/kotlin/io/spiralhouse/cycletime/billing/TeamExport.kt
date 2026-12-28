package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.TeamsTable
import io.spiralhouse.cycletime.infrastructure.config.createPrivateDirectory
import io.spiralhouse.cycletime.infrastructure.database.IssueDependenciesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.selectAll
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Everything a team stored, as JSON, including what was deleted and can still be restored. Any
 * member may download it, whether or not the team pays.
 *
 * It is as large as the team's data, so it is written to a file a few rows at a time and sent from
 * there, one download per team at once: a caller who asks again and again, or reads slowly, holds
 * one file and no memory to speak of.
 */
class TeamExport(
    private val store: AccountsDb,
    /** Where exports are written; only this server's. Null: a new folder in the temp folder. */
    private val folder: Path? = null,
    /** A download still unfinished after this long is given up, so that the team can start another. */
    val timeLimit: Duration = 10.minutes
) {
    private val running = ConcurrentHashMap.newKeySet<String>()

    private val files by lazy {
        folder?.also(::createPrivateDirectory) ?: Files.createTempDirectory("cycletime-exports-")
    }

    init {
        // A server killed during a download leaves a team's data behind.
        folder?.takeIf(Files::isDirectory)?.let { Files.newDirectoryStream(it, "$PREFIX*") }
            ?.use { left -> left.forEach(Files::deleteIfExists) }
    }

    /** An empty file for one export, readable by the server's user only. The caller deletes it. */
    fun newFile(): Path = Files.createTempFile(files, PREFIX, ".json")

    /** Runs [block] as [teamId]'s only export, or returns false when one is under way already. */
    suspend fun alone(teamId: String, block: suspend () -> Unit): Boolean {
        if (!running.add(teamId)) return false
        try {
            block()
        } finally {
            running.remove(teamId)
        }
        return true
    }

    suspend fun write(actorId: String, teamId: String, file: Path): Unit = store.tx {
        AccountService.requireRole(actorId, teamId)
        val team = TeamsTable.selectAll().where { TeamsTable.id eq teamId }.single()[TeamsTable.name]
        val projectIds = ProjectsTable.select(ProjectsTable.id).where { ProjectsTable.teamId eq teamId }
            .map { it[ProjectsTable.id].value }
        val issueIds = IssuesTable.select(IssuesTable.id).where { IssuesTable.projectId inList projectIds }
            .map { it[IssuesTable.id].value }
        // Opened inside the transaction: one that is tried again starts the file again.
        Files.newBufferedWriter(file).use { out ->
            out.append("{\"team\":").append(JsonPrimitive(team).toString())
            out.append(",\"exportedAt\":").append(JsonPrimitive(store.time.now().toString()).toString())
            out.array("projects", ProjectsTable, projectIds) { ProjectsTable.id inList it }
            out.array("issues", IssuesTable, issueIds) { IssuesTable.id inList it }
            out.array("dependencies", IssueDependenciesTable, issueIds) { IssueDependenciesTable.blockedId inList it }
            out.array("labels", IssueLabelsTable, issueIds) { IssueLabelsTable.issueId inList it }
            out.append('}')
        }
    }

    /** Every column, so that a column added later is exported without a change here. */
    private fun Writer.array(
        name: String,
        table: Table,
        ids: List<String>,
        matching: SqlExpressionBuilder.(List<String>) -> Op<Boolean>
    ) {
        append(",\"").append(name).append("\":[")
        var separator = ""
        ids.chunked(ROWS_AT_ONCE).forEach { some ->
            table.selectAll().where { matching(some) }.forEach { row ->
                append(separator).append(table.json(row).toString())
                separator = ","
            }
        }
        append(']')
    }

    private fun Table.json(row: ResultRow) = JsonObject(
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
        const val PREFIX = "cycletime-export-"
        const val ROWS_AT_ONCE = 100
    }
}
