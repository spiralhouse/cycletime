package io.spiralhouse.cycletime.api.routes

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.spiralhouse.cycletime.api.dto.*
import io.spiralhouse.cycletime.api.routes.common.following
import io.spiralhouse.cycletime.api.routes.common.listPage
import io.spiralhouse.cycletime.api.routes.common.*
import io.spiralhouse.cycletime.api.validation.*
import io.spiralhouse.cycletime.application.commands.*
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.*

/**
 * The issue REST API, under `/api/v1/projects/{projectId}/issues`. The unscoped `/api/issues`
 * addresses of earlier versions only answer with where to go instead.
 */
fun Route.configureIssueRoutes() {
    // V1 API - Nested issue routes under project context
    route("/api/v1/projects/{projectId}/issues") {
        configureNestedIssueCrudRoutes()
        configureNestedIssueSpecializedRoutes()
    }

    // Legacy routes - return 404 with migration guidance
    route("/api/issues") {
        configureLegacyIssueRoutes()
    }
}

/**
 * Configures nested CRUD routes for issues under project context (API v1).
 *
 * All routes are scoped to `/api/v1/projects/{projectId}/issues` and enforce
 * project context validation. The projectId is extracted from the URL path
 * rather than the request body.
 */
private fun Route.configureNestedIssueCrudRoutes() {
    createNestedIssueRoute()
    listNestedIssuesRoute()
}

/**
 * Configures nested specialized routes for issues under project context (API v1).
 *
 * These routes handle individual issue operations with project context validation.
 */
private fun Route.configureNestedIssueSpecializedRoutes() {
    route("/{issueId}") {
        getNestedIssueRoute()
        updateNestedIssueRoute()
        deleteNestedIssueRoute()
        nestedStatusTransitionRoute()
        nestedHierarchyRoute()
    }
}

// ================================================================================
// Nested Issue Routes (API v1) - Project Context Required
// ================================================================================

/**
 * Creates a new issue under a specific project context.
 *
 * ## URL Structure
 * `POST /api/v1/projects/{projectId}/issues`
 *
 * ## Key Differences from Legacy Endpoint
 * - ProjectId is extracted from URL path, not request body
 * - Validates that project exists before creating issue
 * - Rejects requests where body projectId differs from URL projectId
 *
 * ## Request Body
 * ```json
 * {
 *   "title": "Implement user authentication",
 *   "description": "Add OAuth2 authentication support",
 *   "type": "STORY",
 *   "parentId": "123e4567-e89b-12d3-a456-426614174001",
 *   "estimate": 5,
 *   "assignee": "john.doe@example.com"
 * }
 * ```
 *
 * Note: `projectId` should NOT be in the request body.
 */
private fun Route.createNestedIssueRoute() {
    post {
        call.logApiOperation("CreateNestedIssue", mapOf("projectId" to call.parameters["projectId"]))

        call.executeServiceCall {
            val projectId = call.extractProjectId()

            // Verify project exists
            val projectService = call.service<ProjectApplicationService>()
            val project = projectService.getProject(projectId)

            if (project == null) {
                call.respondNotFound(
                    "Project not found",
                    "No project exists with ID: ${projectId.value}"
                )
                return@executeServiceCall
            }

            call.validateAndProcess<CreateIssueRequest>(
                validation = { it.validateForCreation() }
            ) { request ->
                // Validate that if projectId is in body, it matches the URL
                if (request.projectId != null && request.projectId != projectId.value) {
                    call.respondBadRequest(
                        "projectId in body must match URL",
                        "URL projectId: ${projectId.value}, Body projectId: ${request.projectId}"
                    )
                    return@validateAndProcess
                }

                val service = call.service<IssueApplicationService>()
                val command = buildCreateIssueCommand(request.copy(projectId = projectId.value))
                val created = service.createIssue(command)
                call.respondCreated(created.toResponse())
            }
        }
    }
}

/**
 * Lists all issues within a specific project.
 *
 * ## URL Structure
 * `GET /api/v1/projects/{projectId}/issues`
 */
private fun Route.listNestedIssuesRoute() {
    get {
        call.logApiOperation("ListNestedIssues", mapOf("projectId" to call.parameters["projectId"]))

        call.executeServiceCall {
            val projectId = call.extractProjectId()

            // Verify project exists first
            val projectService = call.service<ProjectApplicationService>()
            val project = projectService.getProject(projectId)

            if (project == null) {
                call.respondNotFound(
                    "Project not found",
                    "No project exists with ID: ${projectId.value}"
                )
                return@executeServiceCall
            }

            // Get issues for the project
            val issueService = call.service<IssueApplicationService>()
            val page = call.listPage()
            val issues = issueService.getIssuesByProject(projectId, page)
            call.respondOk(
                issues.issues.toIssueListResponse().copy(
                    totalCount = issues.totalCount,
                    offset = page.offset,
                    next = call.following(page, issues.totalCount)
                )
            )
        }
    }
}

/**
 * Retrieves a specific issue within project context.
 *
 * ## URL Structure
 * `GET /api/v1/projects/{projectId}/issues/{issueId}`
 *
 * ## Project Context Validation
 * Returns 404 if the issue exists but doesn't belong to the specified project.
 */
private fun Route.getNestedIssueRoute() {
    get {
        call.logApiOperation("GetNestedIssue", mapOf(
            "projectId" to call.parameters["projectId"],
            "issueId" to call.parameters["issueId"]
        ))

        call.executeServiceCall {
            val projectId = call.extractProjectId()
            val issueId = call.extractIssueId("issueId")

            val service = call.service<IssueApplicationService>()
            val issue = service.getIssue(issueId)

            if (issue == null) {
                call.respondNotFound(
                    "Issue not found",
                    "No issue exists with ID: ${issueId.value}"
                )
                return@executeServiceCall
            }

            // Validate issue belongs to the project
            if (issue.projectId?.value != projectId.value) {
                call.respondNotFound(
                    "Issue not found in project",
                    "Issue ${issueId.value} does not belong to project ${projectId.value}"
                )
                return@executeServiceCall
            }

            call.respondOk(issue.toResponse())
        }
    }
}

/**
 * Updates an issue within project context.
 *
 * ## URL Structure
 * `PUT /api/v1/projects/{projectId}/issues/{issueId}`
 */
private fun Route.updateNestedIssueRoute() {
    put {
        call.logApiOperation("UpdateNestedIssue", mapOf(
            "projectId" to call.parameters["projectId"],
            "issueId" to call.parameters["issueId"]
        ))

        call.executeServiceCall {
            val projectId = call.extractProjectId()
            val issueId = call.extractIssueId("issueId")

            // Verify issue exists and belongs to project
            val service = call.service<IssueApplicationService>()
            val existingIssue = service.getIssue(issueId)

            if (existingIssue == null) {
                call.respondNotFound(
                    "Issue not found",
                    "No issue exists with ID: ${issueId.value}"
                )
                return@executeServiceCall
            }

            if (existingIssue.projectId?.value != projectId.value) {
                call.respondNotFound(
                    "Issue not found in project",
                    "Issue ${issueId.value} does not belong to project ${projectId.value}"
                )
                return@executeServiceCall
            }

            call.validateAndProcess<UpdateIssueRequest>(
                validation = { it.validateForUpdate() }
            ) { request ->
                val command = buildUpdateIssueCommand(issueId, request)
                val updated = service.updateIssue(command)
                call.respondOk(updated.toResponse())
            }
        }
    }
}

/**
 * Deletes an issue within project context.
 *
 * ## URL Structure
 * `DELETE /api/v1/projects/{projectId}/issues/{issueId}`
 */
private fun Route.deleteNestedIssueRoute() {
    delete {
        call.logApiOperation("DeleteNestedIssue", mapOf(
            "projectId" to call.parameters["projectId"],
            "issueId" to call.parameters["issueId"]
        ))

        call.executeServiceCall {
            val projectId = call.extractProjectId()
            val issueId = call.extractIssueId("issueId")

            // Verify issue exists and belongs to project
            val service = call.service<IssueApplicationService>()
            val existingIssue = service.getIssue(issueId)

            if (existingIssue == null) {
                call.respondNotFound(
                    "Issue not found",
                    "No issue exists with ID: ${issueId.value}"
                )
                return@executeServiceCall
            }

            if (existingIssue.projectId?.value != projectId.value) {
                call.respondNotFound(
                    "Issue not found in project",
                    "Issue ${issueId.value} does not belong to project ${projectId.value}"
                )
                return@executeServiceCall
            }

            val force = call.request.queryParameters["force"].toBoolean()
            service.deleteIssue(issueId, force = force, reason = call.request.queryParameters["reason"])
            call.respondNoContent()
        }
    }
}

/**
 * Transitions issue status within project context.
 *
 * ## URL Structure
 * `POST /api/v1/projects/{projectId}/issues/{issueId}/status`
 */
private fun Route.nestedStatusTransitionRoute() {
    post("/status") {
        call.logApiOperation("NestedTransitionIssueStatus", mapOf(
            "projectId" to call.parameters["projectId"],
            "issueId" to call.parameters["issueId"]
        ))

        call.executeServiceCall {
            val projectId = call.extractProjectId()
            val issueId = call.extractIssueId("issueId")

            // Verify issue exists and belongs to project
            val service = call.service<IssueApplicationService>()
            val existingIssue = service.getIssue(issueId)

            if (existingIssue == null) {
                call.respondNotFound(
                    "Issue not found",
                    "No issue exists with ID: ${issueId.value}"
                )
                return@executeServiceCall
            }

            if (existingIssue.projectId?.value != projectId.value) {
                call.respondNotFound(
                    "Issue not found in project",
                    "Issue ${issueId.value} does not belong to project ${projectId.value}"
                )
                return@executeServiceCall
            }

            call.validateAndProcess<StatusTransitionRequest>(
                validation = { it.validateForStatusTransition() }
            ) { request ->
                val newStatus = IssueStatus.fromString(request.status)
                val command = UpdateIssueStatusCommand(issueId, newStatus, request.force, request.reason)
                val updated = service.updateStatus(command)
                call.respondOk(updated.toResponse())
            }
        }
    }
}

/**
 * Retrieves issue hierarchy within project context.
 *
 * ## URL Structure
 * `GET /api/v1/projects/{projectId}/issues/{issueId}/hierarchy`
 */
private fun Route.nestedHierarchyRoute() {
    get("/hierarchy") {
        call.logApiOperation("GetNestedIssueHierarchy", mapOf(
            "projectId" to call.parameters["projectId"],
            "issueId" to call.parameters["issueId"]
        ))

        call.executeServiceCall {
            val projectId = call.extractProjectId()
            val issueId = call.extractIssueId("issueId")

            // Verify issue exists and belongs to project
            val service = call.service<IssueApplicationService>()
            val existingIssue = service.getIssue(issueId)

            if (existingIssue == null) {
                call.respondNotFound(
                    "Issue not found",
                    "No issue exists with ID: ${issueId.value}"
                )
                return@executeServiceCall
            }

            if (existingIssue.projectId?.value != projectId.value) {
                call.respondNotFound(
                    "Issue not found in project",
                    "Issue ${issueId.value} does not belong to project ${projectId.value}"
                )
                return@executeServiceCall
            }

            val page = call.listPage()
            val hierarchy = service.getIssueHierarchyExtended(issueId, page)
            call.respondOk(hierarchy.toResponse().copy(next = call.following(page, hierarchy.totalChildren)))
        }
    }
}

private const val ISSUE_ADDRESS = "/api/v1/projects/{projectId}/issues/{issueId}"

/**
 * Configures legacy issue routes to return 404 with migration guidance.
 *
 * All legacy `/api/issues` endpoints have been removed in favor of `/api/v1/projects/{projectId}/issues`.
 */
private fun Route.configureLegacyIssueRoutes() {
    // Match all HTTP methods for base routes
    get {
        call.respondNotFound(
            "Legacy endpoint not found",
            "This endpoint has been removed. Use /api/v1/projects/{projectId}/issues instead. $SEE_API_DESCRIPTION"
        )
    }

    post {
        call.respondNotFound(
            "Legacy endpoint not found",
            "This endpoint has been removed. Use /api/v1/projects/{projectId}/issues instead. $SEE_API_DESCRIPTION"
        )
    }

    // Individual issue operations
    route("/{id}") {
        get {
            call.respondNotFound(
                "Legacy endpoint not found",
                "This endpoint has been removed. Use $ISSUE_ADDRESS instead. $SEE_API_DESCRIPTION"
            )
        }

        put {
            call.respondNotFound(
                "Legacy endpoint not found",
                "This endpoint has been removed. Use $ISSUE_ADDRESS instead. $SEE_API_DESCRIPTION"
            )
        }

        delete {
            call.respondNotFound(
                "Legacy endpoint not found",
                "This endpoint has been removed. Use $ISSUE_ADDRESS instead. $SEE_API_DESCRIPTION"
            )
        }

        // Status transition
        post("/status") {
            call.respondNotFound(
                "Legacy endpoint not found",
                "This endpoint has been removed. Use $ISSUE_ADDRESS/status instead. $SEE_API_DESCRIPTION"
            )
        }

        // Hierarchy
        get("/hierarchy") {
            call.respondNotFound(
                "Legacy endpoint not found",
                "This endpoint has been removed. Use $ISSUE_ADDRESS/hierarchy instead. $SEE_API_DESCRIPTION"
            )
        }
    }
}

// ================================================================================
// Command Builders
// ================================================================================

/**
 * Builds a CreateIssueCommand from a request DTO.
 * 
 * This function centralizes the mapping logic from API requests to domain commands,
 * ensuring consistent handling of optional fields and type conversions.
 * 
 * @param request The create issue request
 * @return The domain command object
 */
private fun buildCreateIssueCommand(request: CreateIssueRequest): CreateIssueCommand {
    return CreateIssueCommand(
        title = request.title,
        description = request.description,
        type = IssueType.fromString(request.type),
        parentId = request.parentId?.let { IssueId.fromString(it) },
        projectId = request.projectId?.let { ProjectId.fromString(it) },
        estimate = request.estimate?.let { Estimate.of(it) },
        assigneeId = request.assignee
    )
}

/**
 * Builds an UpdateIssueCommand from a request DTO.
 * 
 * @param issueId The ID of the issue to update
 * @param request The update issue request
 * @return The domain command object
 */
private fun buildUpdateIssueCommand(issueId: IssueId, request: UpdateIssueRequest): UpdateIssueCommand {
    return UpdateIssueCommand(
        id = issueId,
        title = request.title,
        description = request.description,
        estimate = request.estimate?.let { Estimate.of(it) },
        assigneeId = request.assignee
    )
}
