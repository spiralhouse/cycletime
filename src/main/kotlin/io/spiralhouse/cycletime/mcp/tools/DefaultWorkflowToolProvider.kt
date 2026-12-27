package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.dto.WorkflowDto
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.WorkflowApplicationService
import io.spiralhouse.cycletime.domain.repositories.WorkflowRepository
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.WorkflowId
import kotlinx.serialization.json.*

/**
 * Default implementation of workflow tool provider.
 *
 * Provides workflow-related tools for MCP operations.
 */
class DefaultWorkflowToolProvider(
    private val workflowService: WorkflowApplicationService,
    private val workflowRepository: WorkflowRepository,
    private val timeProvider: TimeProvider,
    private val issueService: IssueApplicationService
) : AbstractToolProvider() {
    override val namespace: String = "workflow"
    
    override fun getTools(): List<Tool> = emptyList()
    
    override fun getAsyncTools(): List<Tool> = listOf(
        Tool(
            name = "create_workflow",
            description = "Create a new workflow",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("name", buildRequiredStringParam("Workflow name"))
                    put("description", buildOptionalStringParam("Workflow description"))
                    put("stages", buildJsonObject {
                        put("type", "array")
                        put("description", "Workflow stages")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("name", buildJsonObject {
                                    put("type", "string")
                                })
                                put("description", buildJsonObject {
                                    put("type", "string")
                                })
                            })
                        })
                    })
                })
                put("required", buildJsonArray { add("name") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val name = extractRequiredParam(params, "name")
                    val description = extractOptionalParam(params, "description")
                    val stages = params.jsonObject["stages"]?.jsonArray

                    // Create a basic workflow with default initial status and allowed statuses
                    val workflow = io.spiralhouse.cycletime.domain.entities.Workflow.create(
                        name = name,
                        description = description,
                        initialStatus = io.spiralhouse.cycletime.domain.valueobjects.IssueStatus.TODO,
                        allowedStatuses = setOf(
                            io.spiralhouse.cycletime.domain.valueobjects.IssueStatus.TODO,
                            io.spiralhouse.cycletime.domain.valueobjects.IssueStatus.IN_PROGRESS,
                            io.spiralhouse.cycletime.domain.valueobjects.IssueStatus.IN_REVIEW,
                            io.spiralhouse.cycletime.domain.valueobjects.IssueStatus.DONE
                        ),
                        timeProvider = timeProvider
                    )

                    val saved = workflowRepository.save(workflow)

                    buildJsonObject {
                        put("id", saved.id.value.toString())
                        put("name", saved.name)
                        put("description", saved.description ?: "")
                        put("created", true)
                        put("stageCount", stages?.size ?: 0)
                    }
                }
            }
        ),
        Tool(
            name = "get_workflow",
            description = "Get a workflow by ID (optionally include soft-deleted)",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("id", buildRequiredStringParam("Workflow ID"))
                    put("includeDeleted", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Include soft-deleted workflows (default: false)")
                        put("default", false)
                    })
                })
                put("required", buildJsonArray { add("id") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val id = extractRequiredParam(params, "id")
                    val includeDeleted = params.jsonObject["includeDeleted"]?.jsonPrimitive?.boolean ?: false

                    val workflow = if (includeDeleted) {
                        workflowRepository.findIncludingDeleted(WorkflowId.fromString(id))
                    } else {
                        workflowRepository.findById(WorkflowId.fromString(id))
                    }

                    workflow?.let { Json.encodeToJsonElement(WorkflowDto.fromWorkflow(it)) }
                        ?: throw IllegalArgumentException("Workflow not found: $id")
                }
            }
        ),
        Tool(
            name = "list_workflows",
            description = "List all workflows (optionally include soft-deleted)",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("includeDeleted", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Include soft-deleted workflows (default: false)")
                        put("default", false)
                    })
                })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val includeDeleted = params.jsonObject["includeDeleted"]?.jsonPrimitive?.boolean ?: false
                    // Use optimized single query with includeDeleted parameter
                    val workflows = workflowRepository.findAll(includeDeleted = includeDeleted)
                    // Return array of WorkflowDto (not WorkflowListDto) to match test expectations
                    val workflowDtos = workflows.map { WorkflowDto.fromWorkflow(it) }
                    Json.encodeToJsonElement(workflowDtos)
                }
            }
        ),
        Tool(
            name = "delete_workflow",
            description = "Soft-delete a workflow (sets deleted_at timestamp). This is a soft deletion that can be recovered.",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("id", buildRequiredStringParam("Workflow ID"))
                })
                put("required", buildJsonArray { add("id") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val id = extractRequiredParam(params, "id")

                    // Check if workflow exists (including deleted)
                    val workflow = workflowRepository.findIncludingDeleted(WorkflowId.fromString(id))
                        ?: throw IllegalArgumentException("Workflow not found: $id")

                    // Only call softDelete if not already deleted (idempotency)
                    if (workflow.deletedAt == null) {
                        workflowRepository.softDelete(WorkflowId.fromString(id))
                    }

                    buildJsonObject {
                        put("id", id)
                        put("deleted", true)
                    }
                }
            }
        ),
        Tool(
            name = "restore_workflow",
            description = "Restore a soft-deleted workflow (clears deleted_at timestamp)",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("id", buildRequiredStringParam("Workflow ID"))
                })
                put("required", buildJsonArray { add("id") })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val id = extractRequiredParam(params, "id")
                    workflowRepository.restore(WorkflowId.fromString(id))
                    val result = workflowRepository.findById(WorkflowId.fromString(id))
                        ?: throw IllegalArgumentException("Workflow not found after restore: $id")
                    Json.encodeToJsonElement(WorkflowDto.fromWorkflow(result))
                }
            }
        ),
        Tool(
            name = "list_deleted_workflows",
            description = "List all soft-deleted workflows (ordered by deletion date DESC)",
            parametersSchema = buildEmptyPropertiesSchema(),
            handler = ToolHandler.Async { _ ->
                Result.runCatching {
                    val workflowDtos = workflowService.listDeletedWorkflows()
                    Json.encodeToJsonElement(workflowDtos)
                }
            }
        ),
        Tool(
            name = "execute_workflow_stage",
            description = "Move an issue to a workflow stage (a status), if the workflow and the status rules allow it",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    put("workflowId", buildRequiredStringParam("Workflow ID"))
                    put("stage", buildRequiredStringParam("Status to move the issue to, e.g. IN_PROGRESS"))
                    put("issueId", buildRequiredStringParam("Issue ID"))
                })
                put("required", buildJsonArray { 
                    add("workflowId")
                    add("stage")
                    add("issueId")
                })
            },
            handler = ToolHandler.Async { params ->
                Result.runCatching {
                    val workflowId = extractRequiredParam(params, "workflowId")
                    val stage = IssueStatus.fromString(extractRequiredParam(params, "stage"))
                    val issueId = IssueId(extractRequiredParam(params, "issueId"))

                    val workflow = workflowRepository.findById(WorkflowId.fromString(workflowId))
                        ?: throw IllegalArgumentException("Workflow not found: $workflowId")
                    val issue = issueService.moveToStage(issueId, workflow, stage)

                    buildJsonObject {
                        put("workflowId", workflowId)
                        put("issueId", issue.id.value)
                        put("status", issue.status.name)
                        put("nextStages", buildJsonArray {
                            workflow.getValidTransitions(issue.status).forEach { add(it.name) }
                        })
                    }
                }
            }
        )
    )
}
