package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.commands.*
import io.spiralhouse.cycletime.application.services.*
import io.spiralhouse.cycletime.domain.valueobjects.*
import kotlinx.serialization.json.*

/**
 * Default implementation of session tool provider.
 *
 * Provides session-related tools for MCP operations.
 */
class DefaultSessionToolProvider(
    private val sessionService: SessionApplicationService,
    private val issueService: IssueApplicationService
) : AbstractToolProvider() {
    override val namespace: String = "session"
    
    override fun getTools(): List<Tool> = emptyList()
    
    override fun getAsyncTools(): List<Tool> = listOf(
        Tool(
            name = "create_session",
            description = "Create a new work session",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("projectId", buildRequiredStringParam("Project ID for the session"))
                })
                put("required", buildJsonArray { add("projectId") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val projectId = extractRequiredParam(params, "projectId")
                    
                    val command = CreateSessionCommand(
                        projectId = ProjectId(projectId)
                    )
                    val result = sessionService.createSession(command)

                    buildJsonObject {
                        put("message", "Session created for project ${result.projectId?.value ?: "unknown"} (Key: ${result.sessionKey.value})")
                        put("sessionKey", result.sessionKey.value)
                        put("projectId", result.projectId?.value ?: "")
                    }
                }
            }
        ),
        Tool(
            name = "list_active_sessions",
            description = "List active sessions",
            parametersSchema = buildEmptyPropertiesSchema(),
            handler = ToolHandler.Async { _ ->
                Result.runCatching {
                    val sessions = sessionService.listActiveSessions()
                    Json.encodeToJsonElement(sessions)
                }
            }
        ),
        Tool(
            name = "get_session",
            description = "Get session by key",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("sessionKey", buildRequiredStringParam("Session key"))
                })
                put("required", buildJsonArray { add("sessionKey") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val sessionKey = extractRequiredParam(params, "sessionKey")
                    
                    val session = sessionService.getSession(SessionKey(sessionKey))
                        ?: throw IllegalArgumentException("Session not found: $sessionKey")
                    Json.encodeToJsonElement(session)
                }
            }
        ),
        Tool(
            name = "get_next_task",
            description = "Get the next ready task of a project: a task without children, in BACKLOG or TODO, " +
                "with every dependency DONE. With claim, move it to IN_PROGRESS so no other caller gets it",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("projectId", buildRequiredStringParam("Project ID"))
                    put("assigneeId", buildOptionalStringParam("Assignee to claim the task for"))
                    put("claim", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Claim the task (default: false)")
                        put("default", false)
                    })
                })
                put("required", buildJsonArray { add("projectId") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val projectId = ProjectId(extractRequiredParam(params, "projectId"))
                    val assigneeId = extractOptionalParam(params, "assigneeId")
                    val claim = params.jsonObject["claim"]?.jsonPrimitive?.boolean ?: false

                    Json.encodeToJsonElement(issueService.nextTask(projectId, assigneeId, claim))
                }
            }
        ),
        Tool(
            name = "get_active_session",
            description = "Get the currently active session",
            parametersSchema = buildEmptyPropertiesSchema(),
            handler = ToolHandler.Async { _ ->
                Result.runCatching {
                    val sessionListDto = sessionService.listActiveSessions()

                    // Return the first active session or a default response
                    if (sessionListDto.sessions.isNotEmpty()) {
                        Json.encodeToJsonElement(sessionListDto.sessions.first())
                    } else {
                        buildJsonObject {
                            put("id", "no-active-session")
                            put("message", "No active session found")
                        }
                    }
                }
            }
        ),
        Tool(
            name = "list_sessions",
            description = "List all sessions (active and inactive)",
            parametersSchema = buildEmptyPropertiesSchema(),
            handler = ToolHandler.Async { _ ->
                Result.runCatching {
                    // For now, delegate to list active sessions
                    // This can be expanded to include inactive sessions later
                    val sessions = sessionService.listActiveSessions()
                    Json.encodeToJsonElement(sessions)
                }
            }
        )
    )
}