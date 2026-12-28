package io.spiralhouse.cycletime.integration.tasks

import io.spiralhouse.cycletime.test.utils.createProductSchema
import io.spiralhouse.cycletime.application.context.McpSession
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.database.AuditLogsTable
import io.spiralhouse.cycletime.infrastructure.database.SessionStatesTable
import io.spiralhouse.cycletime.infrastructure.database.WorkflowsTable
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAgentStateRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.mcp.tools.DefaultIssueToolProvider
import io.spiralhouse.cycletime.mcp.tools.DefaultProjectToolProvider
import io.spiralhouse.cycletime.mcp.tools.DefaultSessionToolProvider
import io.spiralhouse.cycletime.mcp.tools.Tool
import io.spiralhouse.cycletime.mcp.tools.ToolHandler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

private fun inMemoryDatabase(): Database = Database.connect(
    "jdbc:h2:mem:tools_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    driver = "org.h2.Driver"
).also { transaction(it) { createProductSchema() } }

/** The task tools as an agent calls them, over the real services and, unless given another, an in-memory H2. */
class ToolHarness(
    val database: Database = inMemoryDatabase(),
    unitOfWorkFor: (Database) -> UnitOfWork = ::ExposedUnitOfWork
) {
    val time = MockTimeProvider(Instant.parse("2026-01-01T00:00:00Z"))

    val projects = ExposedProjectRepository(time, database)
    val issues = ExposedIssueRepository(time, database)
    val agents = ExposedAgentStateRepository(time, database)
    val unitOfWork = unitOfWorkFor(database)

    val workspaces = WorkspaceService(projects, agents, unitOfWork, time)
    val nextTasks = NextTaskService(issues, agents, unitOfWork, time)
    private val projectService = ProjectApplicationService(projects, issues, unitOfWork, time)
    val issueService = IssueApplicationService(issues, projects, unitOfWork, time, agents)

    val tools: Map<String, Tool> = listOf(
        DefaultProjectToolProvider(projectService, issueService, nextTasks, workspaces),
        DefaultIssueToolProvider(issueService, nextTasks, workspaces),
        DefaultSessionToolProvider(nextTasks, issueService, workspaces)
    ).flatMap { provider -> provider.getAsyncTools().map { "${provider.namespace}_${it.name}" to it } }.toMap()

    fun close() = TransactionManager.closeAndUnregister(database)

    /**
     * One agent session working in one folder. [session] is the name its claims are held under;
     * by default that of a bridge, which says when it ends.
     */
    inner class Agent(
        val session: String,
        private val folder: String? = "/work/app",
        private val person: Principal = Principal.local
    ) {
        suspend fun <T> inContext(block: suspend () -> T): T =
            withContext(RequestContext(person, folder, session) + McpSession(session, "Claude Code")) { block() }

        suspend fun tryCall(name: String, vararg args: Pair<String, Any?>): Result<JsonElement> = inContext {
            val tool = tools.getValue(name)
            (tool.handler as ToolHandler.Async).handler(json(mapOf(*args)))
        }

        suspend fun call(name: String, vararg args: Pair<String, Any?>): JsonObject =
            tryCall(name, *args).getOrThrow().jsonObject

        /** The message of a call that must be refused. */
        suspend fun refusal(name: String, vararg args: Pair<String, Any?>): String {
            val result = tryCall(name, *args)
            check(result.isFailure) { "$name was not refused: ${result.getOrNull()}" }
            return result.exceptionOrNull()?.message.orEmpty()
        }

        /** Key of the task this session is told to do next, or null. */
        suspend fun next(): String? = call("session_get_next_task").obj("task")?.str("key")
    }

    /** A project linked to the agent's folder, with one story per title. */
    fun plan(agent: Agent, vararg titles: String) = runBlocking {
        agent.call("project_create_project", "name" to "App", "key" to "APP")
        titles.forEach { agent.call("issue_create_issue", "title" to it) }
    }

    private fun json(value: Any?): JsonElement = when (value) {
        null -> JsonPrimitive(null as String?)
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is List<*> -> JsonArray(value.map { json(it) })
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to json(it.value) })
        else -> error("Unsupported argument $value")
    }
}

fun JsonObject.str(name: String): String? = get(name)?.jsonPrimitive?.content
fun JsonObject.obj(name: String): JsonObject? = get(name)?.jsonObject
fun JsonObject.list(name: String): List<JsonElement> = get(name)?.jsonArray.orEmpty()
fun JsonObject.keys(name: String): List<String> =
    list(name).map { if (it is JsonObject) it.str("key")!! else it.jsonPrimitive.content }
