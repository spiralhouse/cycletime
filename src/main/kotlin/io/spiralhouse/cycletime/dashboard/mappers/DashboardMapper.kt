package io.spiralhouse.cycletime.dashboard.mappers

import io.spiralhouse.cycletime.application.dto.ListPage
import io.spiralhouse.cycletime.application.dto.excerpt
import io.spiralhouse.cycletime.dashboard.dto.HierarchyPage
import io.spiralhouse.cycletime.domain.repositories.ProjectSummary
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.dashboard.dto.*
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.valueobjects.IssueType

/**
 * Mapper object for converting domain entities to dashboard DTOs.
 *
 * This mapper provides centralized conversion logic following these principles:
 * - **Stateless**: Pure functions with no side effects
 * - **Domain Protection**: Never exposes internal domain entity mutability
 * - **Type Safety**: Leverages Kotlin type system for compile-time safety
 * - **Efficiency**: Optimized for batch conversions and minimal allocations
 *
 * ## Usage Patterns:
 * ```kotlin
 * val projectDTO = DashboardMapper.toProjectView(project)
 * val issueDTO = DashboardMapper.toIssueView(issue)
 * val hierarchy = DashboardMapper.toProjectHierarchy(project, issues)
 * ```
 *
 * ## Thread Safety:
 * All methods are thread-safe as they are stateless transformations.
 */
object DashboardMapper {

    /**
     * Converts a Project domain entity to ProjectViewDTO.
     *
     * Maps essential project attributes optimized for dashboard display,
     * excluding full aggregate details for efficiency.
     *
     * @param project The domain entity to convert
     * @return Lightweight DTO suitable for dashboard rendering
     */
    fun toProjectView(project: Project): ProjectViewDTO {
        return ProjectViewDTO(
            id = project.id.value,
            name = project.name,
            description = project.description,
            status = project.status.name,
            issueCount = project.issueCount,
            createdAt = project.createdAt,
            updatedAt = project.updatedAt
        )
    }

    /**
     * Converts an Issue domain entity to IssueViewDTO.
     *
     * Maps core issue attributes without deep relationship traversal,
     * enabling efficient batch loading patterns.
     *
     * @param issue The domain entity to convert
     * @return Lightweight DTO suitable for dashboard rendering
     */
    /** Lists pass a null [description]: they carry none, and may not have read it. */
    fun toIssueView(issue: Issue, description: String? = issue.description): IssueViewDTO {
        return IssueViewDTO(
            id = issue.id.value,
            title = issue.title,
            description = description,
            type = issue.type.name,
            status = issue.status.name,
            parentId = issue.parentId?.value,
            projectId = issue.projectId?.value,
            estimate = if (issue.estimate.hasValue()) issue.estimate.value else null,
            assigneeId = issue.assigneeId,
            createdAt = issue.createdAt,
            updatedAt = issue.updatedAt
        )
    }

    /**
     * Builds project hierarchy from project and its issues.
     *
     * Organizes issues into a hierarchical tree structure:
     * - Epics at the top level with their stories and subtasks
     * - Orphaned stories (stories without epic parents) separately listed
     *
     * This method handles the full hierarchy construction avoiding N+1 queries
     * by working with a pre-loaded issue list.
     *
     * @param project The project domain entity
     * @param issues Complete list of issues for this project (pre-loaded)
     * @return Hierarchical view with statistics
     */
    /** The tree of one page of [issues]: all of the project's, in the order they are to be paged in. */
    fun toProjectHierarchy(project: Project, issues: List<Issue>, page: ListPage = ListPage()): ProjectHierarchyDTO {
        val byId = issues.associateBy { it.id }
        val shown = HashSet<IssueId>()
        issues.drop(page.offset).take(page.limit).forEach { first ->
            var issue: Issue? = first
            while (issue != null && shown.add(issue.id)) issue = issue.parentId?.let { byId[it] }
        }

        // Convert the shown issues to DTOs for efficient lookup
        val issueViews = issues.filter { it.id in shown }.map { toIssueView(it, description = null) }
        val issueMap = issueViews.associateBy { it.id }
        val childrenByParent = issueViews.groupBy { it.parentId }

        // Separate issues by type
        val epics = issueViews.filter { it.type == IssueType.EPIC.name }
        val stories = issueViews.filter { it.type == IssueType.STORY.name }
        val subtasks = issueViews.filter { it.type == IssueType.SUBTASK.name }

        // Build epic hierarchy (epics → stories → subtasks)
        val epicNodes = epics.map { epic ->
            buildIssueHierarchy(epic, childrenByParent)
        }

        // Find orphaned stories (stories without epic parents or invalid parent references)
        val orphanedStories = stories.filter { story ->
            story.parentId == null || !issueMap.containsKey(story.parentId)
        }.map { story ->
            buildIssueHierarchy(story, childrenByParent)
        }

        // Calculate statistics
        val statistics = calculateStatistics(
            issues,
            issues.count { it.type == IssueType.STORY && (it.parentId == null || it.parentId !in byId) }
        )

        return ProjectHierarchyDTO(
            project = toProjectView(project),
            epics = epicNodes,
            orphanedStories = orphanedStories,
            statistics = statistics,
            page = HierarchyPage(
                page.offset,
                page.limit,
                issues.size,
                page.following(issues.size)?.let {
                    "/api/v1/dashboard/projects/${project.id.value}?offset=$it&limit=${page.limit}"
                }
            )
        )
    }

    /**
     * Recursively builds issue hierarchy node with children.
     *
     * Constructs a tree structure by finding all direct children of the given issue
     * and recursively building their hierarchies.
     *
     * @param issue Root issue for this hierarchy subtree
     * @param childrenByParent The issues under each issue id
     * @return Hierarchy node with nested children
     */
    private fun buildIssueHierarchy(
        issue: IssueViewDTO,
        childrenByParent: Map<String?, List<IssueViewDTO>>
    ): IssueHierarchyNode {
        // Find direct children of this issue
        val children = childrenByParent[issue.id].orEmpty()

        // Recursively build hierarchy for each child
        val childNodes = children.map { child ->
            buildIssueHierarchy(child, childrenByParent)
        }

        return IssueHierarchyNode(
            issue = issue,
            children = childNodes
        )
    }

    /**
     * Calculates project statistics from issue list.
     *
     * Computes aggregate metrics for dashboard KPIs:
     * - Issue counts by type
     * - Total estimate points (sum of all valid estimates)
     * - Orphaned story count
     *
     * @param issues Complete issue list
     * @param orphanedStoryCount Count of stories without epic parents
     * @return Statistical summary
     */
    private fun calculateStatistics(
        issues: List<Issue>,
        orphanedStoryCount: Int
    ): ProjectStatistics {
        val epicCount = issues.count { it.type == IssueType.EPIC }
        val storyCount = issues.count { it.type == IssueType.STORY }
        val subtaskCount = issues.count { it.type == IssueType.SUBTASK }

        val totalEstimatePoints = issues
            .filter { it.estimate.hasValue() }
            .sumOf { it.estimate.value!! }

        return ProjectStatistics(
            totalIssues = issues.size,
            epicCount = epicCount,
            storyCount = storyCount,
            subtaskCount = subtaskCount,
            orphanedStoryCount = orphanedStoryCount,
            totalEstimatePoints = totalEstimatePoints
        )
    }

    /**
     * Converts a list of projects to project view DTOs.
     *
     * Batch conversion helper for dashboard project lists.
     *
     * @param projects List of project domain entities
     * @return List of lightweight DTOs
     */
    fun toProjectView(project: ProjectSummary, issueCount: Int) = ProjectViewDTO(
        id = project.id.value,
        name = project.name,
        description = excerpt(project.description),
        status = project.status.name,
        issueCount = issueCount,
        createdAt = project.createdAt,
        updatedAt = project.updatedAt
    )

    /**
     * Converts a list of issues to issue view DTOs.
     *
     * Batch conversion helper for dashboard issue lists.
     *
     * @param issues List of issue domain entities
     * @return List of lightweight DTOs
     */
    fun toProjectViews(projects: List<Project>): List<ProjectViewDTO> {
        return projects.map { toProjectView(it) }
    }

    fun toIssueViews(issues: List<Issue>): List<IssueViewDTO> {
        return issues.map { toIssueView(it, description = null) }
    }
}
