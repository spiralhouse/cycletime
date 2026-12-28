package io.spiralhouse.cycletime.api.dto

import io.spiralhouse.cycletime.application.dto.LIST_PAGE
import io.spiralhouse.cycletime.application.dto.ProjectDto
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Response DTO for project data exposed through the REST API.
 */
@Serializable
data class ProjectResponse(
    val id: String,
    val name: String,
    val description: String?,
    val status: String,
    /** The first of them; null in a list. */
    val issueIds: List<String>?,
    val createdAt: String,
    val updatedAt: String,
    val issueCount: Int = 0,
    /** Where all the issues are listed, when [issueIds] are not all of them. */
    val issuesNext: String? = null
) {
    companion object {
        /**
         * Creates a ProjectResponse from an application layer ProjectDto.
         */
        fun fromDto(dto: ProjectDto): ProjectResponse {
            val part = dto.issues.take(LIST_PAGE).map { it.value }
            return ProjectResponse(
                id = dto.id.value,
                name = dto.name,
                description = dto.description,
                status = dto.status.value,
                issueIds = part,
                createdAt = dto.createdAt.toString(),
                updatedAt = dto.updatedAt.toString(),
                issueCount = dto.issueCount,
                issuesNext = "/api/v1/projects/${dto.id.value}/issues".takeIf { dto.issues.size > part.size }
            )
        }

        /** As a list carries it: without issue ids. [dto] already holds only the start of its description. */
        fun listed(dto: ProjectDto) = fromDto(dto).copy(issueIds = null)
    }
}

@Serializable
data class ProjectListResponse(
    val projects: List<ProjectResponse>,
    val totalCount: Int,
    val offset: Int = 0,
    val next: String? = null
) {
    companion object {
        /**
         * Creates a ProjectListResponse from application layer DTOs.
         */
        fun fromProjectList(projects: List<ProjectDto>): ProjectListResponse {
            return ProjectListResponse(
                projects = projects.map { ProjectResponse.listed(it) },
                totalCount = projects.size
            )
        }
    }
}