package io.spiralhouse.cycletime.test.utils

import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.application.services.WorkflowApplicationService
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedSessionRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedWorkflowRepository
import io.spiralhouse.cycletime.mcp.tools.*
import kotlinx.serialization.json.*
import org.jetbrains.exposed.sql.statements.StatementType
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

/**
 * The planning tools wired as in production (same connection pool settings and isolation),
 * with helpers to call them by their registered MCP names.
 */
class PlanningToolsFixture private constructor(private val database: DefaultDatabaseProvider) : AutoCloseable {

    private val providers: List<ToolProvider>

    init {
        val time = SystemTimeProvider()
        val db = database.getDatabase()
        val projects = ExposedProjectRepository(time, db)
        val issues = ExposedIssueRepository(time, db)
        val workflows = ExposedWorkflowRepository(time, db)
        val unitOfWork = ExposedUnitOfWork(db)
        val issueService = IssueApplicationService(issues, projects, unitOfWork, time)
        val projectService = ProjectApplicationService(projects, issues, unitOfWork, time)
        val sessionService = SessionApplicationService(ExposedSessionRepository(time, db), projects, unitOfWork, time)
        val workflowService = WorkflowApplicationService(workflows, unitOfWork, time)
        providers = listOf(
            DefaultProjectToolProvider(projectService, projects),
            DefaultIssueToolProvider(issueService, issues),
            DefaultSessionToolProvider(sessionService, issueService),
            DefaultWorkflowToolProvider(workflowService, workflows, time, issueService)
        )
    }

    suspend fun call(name: String, params: JsonObjectBuilder.() -> Unit = {}): Result<JsonElement> {
        val tool = providers
            .flatMap { provider -> provider.getAsyncTools().map { "${provider.namespace}_${it.name}" to it } }
            .toMap()
            .getValue(name)
        return (tool.handler as ToolHandler.Async).handler(buildJsonObject(params))
    }

    private suspend fun id(name: String, params: JsonObjectBuilder.() -> Unit): String =
        call(name, params).getOrThrow().jsonObject.getValue("id").jsonPrimitive.content

    suspend fun createProject(): String = id("project_create_project") { put("name", "Plan ${UUID.randomUUID()}") }

    suspend fun createIssue(project: String, title: String, extra: JsonObjectBuilder.() -> Unit = {}): String =
        id("issue_create_issue") {
            put("title", title)
            put("projectId", project)
            extra()
        }

    suspend fun createWorkflow(): String = id("workflow_create_workflow") { put("name", "Delivery") }

    suspend fun getIssue(issue: String): JsonObject =
        call("issue_get_issue") { put("id", issue) }.getOrThrow().jsonObject

    suspend fun dependencies(issue: String): List<String> =
        getIssue(issue).getValue("dependencies").jsonArray.map { it.jsonPrimitive.content }

    suspend fun listIds(filter: JsonObjectBuilder.() -> Unit): List<String> =
        call("issue_list_issues", filter).getOrThrow().jsonObject.getValue("issues").jsonArray
            .map { it.jsonObject.getValue("id").jsonPrimitive.content }

    suspend fun claim(project: String, assignee: String? = null): JsonObject =
        call("session_get_next_task") {
            put("projectId", project)
            put("claim", true)
            assignee?.let { put("assigneeId", it) }
        }.getOrThrow().jsonObject

    suspend fun setStatus(issue: String, status: String): JsonObject =
        call("issue_update_issue") {
            put("id", issue)
            put("status", status)
        }.getOrThrow().jsonObject

    suspend fun executeStage(workflow: String, issue: String, stage: String): Result<JsonElement> =
        call("workflow_execute_workflow_stage") {
            put("workflowId", workflow)
            put("issueId", issue)
            put("stage", stage)
        }

    /** Number of SQL statements executed while running [block], as counted by H2 itself. */
    suspend fun countQueries(block: suspend () -> Unit): Int {
        val db = database.getDatabase()
        transaction(db) {
            exec("SET QUERY_STATISTICS FALSE")
            exec("SET QUERY_STATISTICS TRUE")
        }
        block()
        return transaction(db) {
            exec(
                "SELECT COALESCE(SUM(execution_count), 0) FROM information_schema.query_statistics " +
                    "WHERE UPPER(sql_statement) LIKE 'SELECT %FROM %' OR UPPER(sql_statement) LIKE 'UPDATE %'",
                explicitStatementType = StatementType.SELECT
            ) { rows -> if (rows.next()) rows.getInt(1) else 0 }!!
        }
    }

    override fun close() = database.close()

    companion object {
        fun inMemory(): PlanningToolsFixture =
            open("jdbc:h2:mem:planning_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")

        fun open(jdbcUrl: String): PlanningToolsFixture =
            PlanningToolsFixture(DefaultDatabaseProvider(DatabaseConfig(jdbcUrl = jdbcUrl)))
    }
}
