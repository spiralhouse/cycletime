package io.spiralhouse.cycletime.dashboard.routes

import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.spiralhouse.cycletime.application.dto.ListPage
import io.spiralhouse.cycletime.api.routes.common.following
import io.spiralhouse.cycletime.api.routes.common.listPage
import io.spiralhouse.cycletime.api.routes.common.*
import io.spiralhouse.cycletime.application.services.DashboardApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId

/** The dashboard's pages, and the JSON API with the same data. Nothing is cached. */
fun Route.configureDashboardRoutes() {
    // JSON API routes
    route("/api/v1/dashboard") {
        listProjectsRoute()
        getProjectHierarchyRoute()
        getStorySubtasksRoute()
    }

    dashboardPages()
}

/**
 * Lists all projects with basic information.
 *
 * ## Response Format
 * ```json
 * [
 *   {
 *     "id": "proj-123",
 *     "name": "My Project",
 *     "description": "Project description",
 *     "status": "ACTIVE",
 *     "issueCount": 42,
 *     "createdAt": "2024-01-01T00:00:00Z",
 *     "updatedAt": "2024-01-15T12:30:00Z"
 *   }
 * ]
 * ```
 *
 * ## Performance
 * - Single database query
 * - Efficient for dashboard homepage
 */
private fun Route.listProjectsRoute() {
    get {
        call.logApiOperation("ListDashboardProjects")

        call.executeServiceCall {
            val service = call.service<DashboardApplicationService>()
            val page = call.listPage()
            val projects = service.listProjects(page)
            call.sayWhatIsLeftOut(page, projects.total)
            call.respondOk(projects.items)
        }
    }
}

/**
 * Retrieves complete project hierarchy with organized issues.
 *
 * ## Path Parameters
 * - `id` - The UUID of the project
 *
 * ## Response Format
 * ```json
 * {
 *   "project": { ... },
 *   "epics": [
 *     {
 *       "issue": { ... },
 *       "children": [
 *         {
 *           "issue": { ... },
 *           "children": [ ... ]
 *         }
 *       ]
 *     }
 *   ],
 *   "orphanedStories": [ ... ],
 *   "statistics": {
 *     "totalIssues": 100,
 *     "epicCount": 10,
 *     "storyCount": 40,
 *     "subtaskCount": 50,
 *     "orphanedStoryCount": 2,
 *     "totalEstimatePoints": 250
 *   }
 * }
 * ```
 *
 * ## Error Responses
 * - `400` - Invalid project ID format
 * - `404` - Project not found
 *
 * ## Performance per project
 * - Two database queries: project + all issues
 * - Hierarchy built in-memory (no N+1 queries)
 */
private fun Route.getProjectHierarchyRoute() {
    get("/projects/{id}") {
        call.logApiOperation("GetProjectHierarchy", mapOf("id" to call.parameters["id"]))

        call.executeServiceCall {
            val projectId = try {
                call.extractProjectId("id")
            } catch (e: IllegalArgumentException) {
                // Invalid UUID format
                call.respondBadRequest(
                    error = "Invalid project ID format",
                    details = e.message ?: "The provided project ID is not a valid UUID"
                )
                return@executeServiceCall
            }

            val page = call.listPage() // a bad one is a bad request, not "not found"
            val service = call.service<DashboardApplicationService>()

            try {
                val hierarchy = service.getProjectHierarchy(projectId, page)
                call.respondOk(hierarchy)
            } catch (e: IllegalArgumentException) {
                // Project not found
                call.respondNotFound(
                    error = "Project not found",
                    details = e.message ?: "No project exists with ID: ${projectId.value}"
                )
            }
        }
    }
}

/**
 * Retrieves all subtasks for a specific story.
 *
 * ## Path Parameters
 * - `id` - The UUID of the story
 *
 * ## Response Format
 * ```json
 * [
 *   {
 *     "id": "issue-123",
 *     "title": "Implement feature X",
 *     "description": "...",
 *     "type": "SUBTASK",
 *     "status": "IN_PROGRESS",
 *     "parentId": "story-456",
 *     "projectId": "proj-789",
 *     "estimate": 3,
 *     "assigneeId": "user-101",
 *     "createdAt": "2024-01-01T00:00:00Z",
 *     "updatedAt": "2024-01-15T12:30:00Z"
 *   }
 * ]
 * ```
 *
 * ## Error Responses
 * - `400` - Invalid story ID format
 * - `404` - Story not found
 *
 * ## Performance per story
 * - Single database query for subtasks
 */
private fun Route.getStorySubtasksRoute() {
    get("/stories/{id}/subtasks") {
        call.logApiOperation("GetStorySubtasks", mapOf("id" to call.parameters["id"]))

        call.executeServiceCall {
            val storyId = try {
                call.extractIssueId("id")
            } catch (e: IllegalArgumentException) {
                // Invalid UUID format
                call.respondBadRequest(
                    error = "Invalid issue ID format",
                    details = e.message ?: "The provided issue ID is not a valid UUID"
                )
                return@executeServiceCall
            }

            val page = call.listPage()
            val service = call.service<DashboardApplicationService>()

            try {
                val subtasks = service.getStorySubtasks(storyId, page)
                call.sayWhatIsLeftOut(page, subtasks.total)
                call.respondOk(subtasks.items)
            } catch (e: IllegalArgumentException) {
                // Story not found or not a story type
                call.respondNotFound(
                    error = "Story not found",
                    details = e.message ?: "No story exists with ID: ${storyId.value}"
                )
            }
        }
    }
}

/** For a list sent as a bare array: how many there are, and where the next part is. */
private fun ApplicationCall.sayWhatIsLeftOut(page: ListPage, total: Int) {
    response.header("X-Total-Count", total.toString())
    following(page, total)?.let { response.header(HttpHeaders.Link, "<$it>; rel=\"next\"") }
}
