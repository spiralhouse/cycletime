package io.spiralhouse.cycletime.application.commands

import io.spiralhouse.cycletime.domain.valueobjects.*

/**
 * Command to create a new issue.
 */
data class CreateIssueCommand(
    val title: String,
    val description: String? = null,
    val type: IssueType,
    val parentId: IssueId? = null,
    val projectId: ProjectId? = null,
    val estimate: Estimate? = null,
    val assigneeId: String? = null,
    val priority: Priority? = null,
    val position: Int? = null,
    val labels: List<String> = emptyList(),
    val blockedBy: List<IssueId> = emptyList()
)

/** Fields of an issue that an update can empty. */
enum class IssueField { DESCRIPTION, ESTIMATE, ASSIGNEE, PARENT, POSITION }

/**
 * Command to update an existing issue. A null field is left as it is; name it in [clear] to
 * empty it. [force] lets a status change to done or in progress ignore open blockers.
 */
data class UpdateIssueCommand(
    val id: IssueId,
    val title: String? = null,
    val description: String? = null,
    val estimate: Estimate? = null,
    val assigneeId: String? = null,
    val status: IssueStatus? = null,
    val priority: Priority? = null,
    val parentId: IssueId? = null,
    val position: Int? = null,
    val labels: List<String>? = null,
    val addBlockedBy: List<IssueId> = emptyList(),
    val removeBlockedBy: List<IssueId> = emptyList(),
    val clear: Set<IssueField> = emptySet(),
    val force: Boolean = false,
    val reason: String? = null,
    /** The status the caller last saw; the change is refused when it is no longer that. */
    val expectedStatus: IssueStatus? = null,
    /** [force] overrides another session's hold only, not blockers or unfinished subtasks. */
    val forceHoldOnly: Boolean = false
)

/**
 * One issue of a batch. [parent] and [blockedBy] may name the [ref] of another issue in the
 * same batch, or an existing issue by key or id.
 */
data class NewIssue(
    val title: String,
    val ref: String? = null,
    val description: String? = null,
    val type: IssueType? = null,
    val parent: String? = null,
    val blockedBy: List<String> = emptyList(),
    val priority: Priority? = null,
    val estimate: Estimate? = null,
    val assigneeId: String? = null,
    val labels: List<String> = emptyList()
)

/**
 * Command to update issue status.
 */
data class UpdateIssueStatusCommand(
    val issueId: IssueId,
    val newStatus: IssueStatus,
    val force: Boolean = false,
    val reason: String? = null
)

/**
 * Command to move an issue to a different parent.
 */
data class MoveIssueCommand(
    val issueId: IssueId,
    val newParentId: IssueId?
)

/**
 * Command to add a blocker (another issue blocks this one).
 */
data class AddBlockerCommand(
    val issueId: IssueId,
    val blockerId: IssueId
)

/**
 * Command to remove a blocker.
 */
data class RemoveBlockerCommand(
    val issueId: IssueId,
    val blockerId: IssueId
)
