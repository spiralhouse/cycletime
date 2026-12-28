package io.spiralhouse.cycletime.mcp.providers

import io.spiralhouse.cycletime.application.dto.LIST_PAGE
import io.spiralhouse.cycletime.application.dto.ListPage
import io.spiralhouse.cycletime.application.dto.ProjectDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import io.spiralhouse.cycletime.mcp.resources.ResourceProvider
import io.spiralhouse.cycletime.mcp.resources.Resource
import io.spiralhouse.cycletime.mcp.resources.ResourceContent
import io.spiralhouse.cycletime.mcp.resources.ResourceFilter
import io.spiralhouse.cycletime.mcp.resources.ResourcePagination
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.SessionKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/**
 * Default implementation of ProjectResourceProvider.
 * Provides access to project data through MCP Resource protocol.
 */
class DefaultProjectResourceProvider(
    private val projectService: ProjectApplicationService
) : ProjectResourceProvider, ResourceProvider {
    
    override val name: String = "projects"
    override val isRunning: Boolean = true
    
    override suspend fun start() {
        // Provider is always ready
    }
    
    override suspend fun stop() {
        // No cleanup needed
    }
    
    override suspend fun listResources(
        filter: ResourceFilter?,
        pagination: ResourcePagination?
    ): List<Resource> {
        /**
         * SPI-718: Resource discovery uses template-based URIs.
         * Individual resource enumeration is not implemented in this version.
         * Dynamic resource discovery will be implemented in follow-up issue.
         *
         * Template resources like "cycletime://projects/{id}" are registered at startup.
         * Actual resources like "cycletime://projects/uuid-here" are accessible via
         * readResource() but not enumerated in listResources().
         */
        return listOf(
            Resource(
                uri = "cycletime://projects",
                name = "CycleTime Projects",
                description = "List of all projects in the CycleTime system",
                mimeType = "application/json"
            ),
            Resource(
                uri = "cycletime://projects/{id}",
                name = "CycleTime Project",
                description = "Individual project resource by ID",
                mimeType = "application/json"
            )
        )
    }
    
    override suspend fun getResource(uri: String): Resource? {
        return when (uri.substringBefore('?')) {
            "cycletime://projects" -> Resource(
                uri = "cycletime://projects",
                name = "CycleTime Projects",
                description = "List of all projects in the CycleTime system",
                mimeType = "application/json"
            )
            else -> {
                // Check for project ID pattern: cycletime://projects/{id}
                val projectsPrefix = "cycletime://projects/"
                if (uri.startsWith(projectsPrefix)) {
                    val idPart = uri.substring(projectsPrefix.length)
                    // Must have non-empty ID and no additional path segments
                    if (idPart.isNotEmpty() && !idPart.contains('/')) {
                        Resource(
                            uri = uri,
                            name = "CycleTime Project",
                            description = "Individual project resource by ID",
                            mimeType = "application/json"
                        )
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }
    }
    
    override suspend fun readResource(uri: String): String {
        return when (uri.substringBefore('?')) {
            "cycletime://projects" -> {
                val address = Address(uri)
                val projects = projectService.listProjects(address.page)
                address.listing(
                    "projects",
                    projects.projects.map { Json.encodeToJsonElement(it).without("issues") },
                    projects.totalCount,
                    "cycletime://projects/{id} gives one project with its description"
                )
            }
            else -> {
                if (uri.startsWith("cycletime://projects/")) {
                    // Extract project ID and get specific project
                    val projectIdString = uri.substringAfterLast("/")
                    try {
                        val projectId = ProjectId(projectIdString)
                        val project = projectService.getProject(projectId)
                            ?: throw IllegalArgumentException("Project not found: $projectIdString")
                        oneProject(project)
                    } catch (e: Exception) {
                        throw IllegalArgumentException("Project not found: $projectIdString", e)
                    }
                } else {
                    throw IllegalArgumentException("Resource not found: $uri")
                }
            }
        }
    }
    
    /** The project in full, but no more of its issues' ids than a page. */
    private fun oneProject(project: ProjectDto): String {
        if (project.issues.size <= LIST_PAGE) return Json.encodeToString(project)
        val part = Json.encodeToJsonElement(project.copy(issues = project.issues.take(LIST_PAGE))).jsonObject
        val more = "The first $LIST_PAGE issue ids. cycletime://issues?project=${project.id.value} lists them all"
        return JsonObject(part + ("more" to JsonPrimitive(more))).toString()
    }

    override suspend fun searchResources(query: String): List<Resource> {
        return listResources()
    }
    
    override suspend fun updateResource(uri: String, content: ResourceContent) {
        throw UnsupportedOperationException("Project resources are read-only")
    }
}

/**
 * Default implementation of IssueResourceProvider.
 */
class DefaultIssueResourceProvider(
    private val issueService: IssueApplicationService
) : IssueResourceProvider, ResourceProvider {
    
    override val name: String = "issues"
    override val isRunning: Boolean = true
    
    override suspend fun start() {
        // Provider is always ready
    }
    
    override suspend fun stop() {
        // No cleanup needed
    }
    
    override suspend fun listResources(
        filter: ResourceFilter?,
        pagination: ResourcePagination?
    ): List<Resource> {
        /**
         * SPI-718: Resource discovery uses template-based URIs.
         * Individual resource enumeration is not implemented in this version.
         * Dynamic resource discovery will be implemented in follow-up issue.
         *
         * Template resources like "cycletime://issues/{id}" are registered at startup.
         * Actual resources like "cycletime://issues/uuid-here" are accessible via
         * readResource() but not enumerated in listResources().
         */
        return listOf(
            Resource(
                uri = "cycletime://issues",
                name = "CycleTime Issues",
                description = "List of all issues in the CycleTime system",
                mimeType = "application/json"
            ),
            Resource(
                uri = "cycletime://issues/{id}",
                name = "CycleTime Issue",
                description = "Individual issue resource by ID",
                mimeType = "application/json"
            )
        )
    }
    
    override suspend fun getResource(uri: String): Resource? {
        return when (uri.substringBefore('?')) {
            "cycletime://issues" -> Resource(
                uri = "cycletime://issues",
                name = "CycleTime Issues",
                description = "List of all issues in the CycleTime system",
                mimeType = "application/json"
            )
            else -> {
                // Check for issue ID pattern: cycletime://issues/{id}
                val issuesPrefix = "cycletime://issues/"
                if (uri.startsWith(issuesPrefix)) {
                    val idPart = uri.substring(issuesPrefix.length)
                    // Must have non-empty ID and no additional path segments
                    if (idPart.isNotEmpty() && !idPart.contains('/')) {
                        Resource(
                            uri = uri,
                            name = "CycleTime Issue",
                            description = "Individual issue resource by ID",
                            mimeType = "application/json"
                        )
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }
    }
    
    override suspend fun readResource(uri: String): String {
        return when (uri.substringBefore('?')) {
            "cycletime://issues" -> {
                val address = Address(uri)
                val projectId = address.parameter("project")?.let { ProjectId(it) }
                val issues = issueService.listIssues(address.page, projectId)
                address.listing(
                    "issues",
                    issues.issues.map { Json.encodeToJsonElement(it).without("description") },
                    issues.totalCount,
                    "cycletime://issues/{id} gives one task with its description"
                )
            }
            else -> {
                if (uri.startsWith("cycletime://issues/")) {
                    // Extract issue ID and get specific issue
                    val issueIdString = uri.substringAfterLast("/")
                    try {
                        val issueId = IssueId(issueIdString)
                        val issue = issueService.getIssue(issueId)
                            ?: throw IllegalArgumentException("Issue not found: $issueIdString")
                        Json.encodeToString(issue)
                    } catch (e: Exception) {
                        throw IllegalArgumentException("Issue not found: $issueIdString", e)
                    }
                } else {
                    throw IllegalArgumentException("Resource not found: $uri")
                }
            }
        }
    }
    
    override suspend fun searchResources(query: String): List<Resource> {
        return listResources()
    }
    
    override suspend fun updateResource(uri: String, content: ResourceContent) {
        throw UnsupportedOperationException("Issue resources are read-only")
    }
}

/**
 * Default implementation of SessionResourceProvider.
 */
class DefaultSessionResourceProvider(
    private val sessionService: SessionApplicationService
) : SessionResourceProvider, ResourceProvider {
    
    override val name: String = "sessions"
    override val isRunning: Boolean = true
    
    override suspend fun start() {
        // Provider is always ready
    }
    
    override suspend fun stop() {
        // No cleanup needed
    }
    
    override suspend fun listResources(
        filter: ResourceFilter?,
        pagination: ResourcePagination?
    ): List<Resource> {
        return listOf(
            Resource(
                uri = "cycletime://sessions",
                name = "CycleTime Sessions",
                description = "List of all sessions in the CycleTime system",
                mimeType = "application/json"
            ),
            Resource(
                uri = "cycletime://sessions/{id}",
                name = "CycleTime Session",
                description = "Individual session resource by ID",
                mimeType = "application/json"
            ),
            Resource(
                uri = "cycletime://sessions/active",
                name = "Active Sessions",
                description = "List of currently active sessions",
                mimeType = "application/json"
            )
        )
    }
    
    override suspend fun getResource(uri: String): Resource? {
        return when (uri.substringBefore('?')) {
            "cycletime://sessions" -> Resource(
                uri = "cycletime://sessions",
                name = "CycleTime Sessions",
                description = "List of all sessions in the CycleTime system",
                mimeType = "application/json"
            )
            "cycletime://sessions/active" -> Resource(
                uri = "cycletime://sessions/active",
                name = "Active Sessions",
                description = "List of currently active sessions",
                mimeType = "application/json"
            )
            else -> {
                // Check for session ID pattern (but exclude "active" which is handled above)
                if (uri.startsWith("cycletime://sessions/") && uri.length > "cycletime://sessions/".length && !uri.endsWith("/active")) {
                    Resource(
                        uri = uri,
                        name = "CycleTime Session",
                        description = "Individual session resource by ID",
                        mimeType = "application/json"
                    )
                } else {
                    null
                }
            }
        }
    }
    
    override suspend fun readResource(uri: String): String {
        return when (uri.substringBefore('?')) {
            "cycletime://sessions", "cycletime://sessions/active" -> {
                val address = Address(uri)
                val sessions = sessionService.listActiveSessions(address.page.limit, address.page.offset)
                address.listing(
                    "sessions",
                    sessions.sessions.map { Json.encodeToJsonElement(it).without("currentContext") },
                    sessions.totalCount,
                    "cycletime://sessions/{id} gives one session with its context"
                )
            }
            else -> {
                if (uri.startsWith("cycletime://sessions/") && !uri.endsWith("/active")) {
                    // Extract session ID and get specific session
                    val sessionIdString = uri.substringAfterLast("/")
                    try {
                        val sessionKey = SessionKey(sessionIdString)
                        val session = sessionService.getSession(sessionKey)
                            ?: throw IllegalArgumentException("Session not found: $sessionIdString")
                        Json.encodeToString(session)
                    } catch (e: Exception) {
                        throw IllegalArgumentException("Session not found: $sessionIdString", e)
                    }
                } else {
                    throw IllegalArgumentException("Resource not found: $uri")
                }
            }
        }
    }
    
    override suspend fun searchResources(query: String): List<Resource> {
        return listResources()
    }
    
    override suspend fun updateResource(uri: String, content: ResourceContent) {
        throw UnsupportedOperationException("Session resources are read-only")
    }
}

/** An address of a list, such as `cycletime://issues?offset=100`. */
private class Address(uri: String) {
    private val path = uri.substringBefore('?')
    private val parameters = uri.substringAfter('?', "").split('&').filter { '=' in it }
        .associate { it.substringBefore('=') to it.substringAfter('=') }
    val page = ListPage.of(parameters["offset"], parameters["limit"])

    fun parameter(name: String): String? = parameters[name]

    /** One page of [name], with how many there are, where the rest is and how to read one whole. */
    fun listing(name: String, entries: List<JsonElement>, total: Int, whole: String): String = buildJsonObject {
        put(name, JsonArray(entries))
        put("totalCount", total)
        put("offset", page.offset)
        page.following(total)?.let { offset ->
            val kept = parameters.filterKeys { it != "offset" }.map { "${it.key}=${it.value}" }
            put("next", "$path?" + (kept + "offset=$offset").joinToString("&"))
        }
        put("one", whole)
    }.toString()
}

private fun JsonElement.without(vararg names: String) = JsonObject(jsonObject - names.toSet())
