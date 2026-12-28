package io.spiralhouse.cycletime.application.dto

import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.valueobjects.*
import io.spiralhouse.cycletime.infrastructure.serialization.InstantSerializer
import io.spiralhouse.cycletime.infrastructure.serialization.NullableInstantSerializer
import io.spiralhouse.cycletime.infrastructure.serialization.IssueIdSerializer
import io.spiralhouse.cycletime.infrastructure.serialization.ProjectIdSerializer
import io.spiralhouse.cycletime.infrastructure.serialization.NullableIssueIdSerializer
import io.spiralhouse.cycletime.infrastructure.serialization.NullableProjectIdSerializer
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Data Transfer Object representing an Issue for the application layer.
 * Used to transfer issue data between layers without exposing domain entity internals.
 */
@Serializable
data class IssueDto(
    @Serializable(with = IssueIdSerializer::class)
    val id: IssueId,
    val title: String,
    val description: String?,
    val type: IssueType,
    val status: IssueStatus,
    @Serializable(with = NullableIssueIdSerializer::class)
    val parentId: IssueId?,
    @Serializable(with = NullableProjectIdSerializer::class)
    val projectId: ProjectId?,
    val estimate: Estimate,
    val assigneeId: String?,
    val blockedBy: List<@Serializable(with = IssueIdSerializer::class) IssueId>,
    @Serializable(with = InstantSerializer::class)
    val createdAt: Instant,
    @Serializable(with = InstantSerializer::class)
    val updatedAt: Instant,
    @Serializable(with = NullableInstantSerializer::class)
    val deletedAt: Instant? = null,
    val priority: Priority = Priority.NONE,
    val number: Int? = null,
    val position: Int? = null,
    val labels: List<String> = emptyList(),
    val blockedReason: String? = null
) {
    companion object {
        /**
         * Creates an IssueDto from a domain Issue entity.
         */
        /**
         * As a list carries it: without the description, which the list may not even have read,
         * and with the start of a block reason.
         */
        fun listed(issue: Issue): IssueDto =
            fromIssue(issue, description = null).copy(blockedReason = excerpt(issue.blockedReason))

        fun fromIssue(issue: Issue, description: String? = issue.description): IssueDto {
            return IssueDto(
                id = issue.id,
                title = OneLine.clean(issue.title),
                description = description,
                type = issue.type,
                status = issue.status,
                parentId = issue.parentId,
                projectId = issue.projectId,
                estimate = issue.estimate,
                assigneeId = issue.assigneeId,
                blockedBy = issue.blockedBy,
                createdAt = issue.createdAt,
                updatedAt = issue.updatedAt,
                deletedAt = issue.deletedAt,
                priority = issue.priority,
                number = issue.number,
                position = issue.position,
                labels = issue.labels.map(OneLine::clean),
                blockedReason = issue.blockedReason
            )
        }
    }
}

/**
 * Data Transfer Object containing a list of issues.
 */
@Serializable
data class IssueListDto(
    val issues: List<IssueDto>,
    val totalCount: Int
) {
    companion object {
        /** [issues] as listed, a part of [total] of them. */
        fun fromIssues(issues: List<Issue>, total: Int = issues.size): IssueListDto {
            return IssueListDto(
                issues = issues.map { IssueDto.listed(it) },
                totalCount = total
            )
        }
    }
}

/**
 * Data Transfer Object representing an issue hierarchy.
 */
@Serializable
data class IssueHierarchyDto(
    val issue: IssueDto,
    val children: List<IssueHierarchyDto>
) {
    companion object {
        fun fromIssueWithChildren(
            issue: Issue,
            childHierarchies: List<IssueHierarchyDto> = emptyList()
        ): IssueHierarchyDto {
            return IssueHierarchyDto(
                issue = IssueDto.fromIssue(issue),
                children = childHierarchies
            )
        }
    }
}

/**
 * Extended Data Transfer Object for issue hierarchy that includes parent and descendant count.
 */
@Serializable
data class IssueHierarchyExtendedDto(
    val issue: IssueDto,
    val parent: IssueDto?,
    val children: List<IssueDto>,
    val totalDescendants: Int,
    /** [children] may be a part of them. */
    val totalChildren: Int = children.size
) {
    companion object {
        fun fromIssueWithParentAndChildren(
            issue: Issue,
            parent: Issue?,
            children: List<Issue>,
            totalDescendants: Int,
            totalChildren: Int = children.size
        ): IssueHierarchyExtendedDto {
            return IssueHierarchyExtendedDto(
                issue = IssueDto.fromIssue(issue),
                parent = parent?.let { IssueDto.listed(it) },
                children = children.map { IssueDto.listed(it) },
                totalDescendants = totalDescendants,
                totalChildren = totalChildren
            )
        }
    }
}
