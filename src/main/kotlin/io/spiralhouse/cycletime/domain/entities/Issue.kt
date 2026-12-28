package io.spiralhouse.cycletime.domain.entities

import io.spiralhouse.cycletime.domain.TextLimits
import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.domain.exceptions.DomainException
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.*
import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Immutable snapshot of an Issue entity's state.
 * Used for persistence and serialization without exposing internal mutability.
 */
@Serializable
data class IssueSnapshot(
    val id: IssueId,
    val title: String,
    val description: String?,
    val type: IssueType,
    val status: IssueStatus,
    val parentId: IssueId?,
    val projectId: ProjectId?,
    val estimate: Estimate,
    val assigneeId: String?,
    val blockedBy: List<IssueId>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant? = null,
    val priority: Priority = Priority.NONE,
    val number: Int? = null,
    val position: Int? = null,
    val labels: List<String> = emptyList(),
    val blockedReason: String? = null,
    val claimedBy: String? = null,
    val claimedAt: Instant? = null,
    /** The issue was read without its description, which a save must then leave as it is. */
    val descriptionOmitted: Boolean = false
)

/**
 * Domain entity representing an Issue with rich business logic.
 *
 * An Issue represents work items in the system with support for hierarchy,
 * status transitions, estimation, and blockers.
 *
 * Besides parent/child there is one relationship between issues, "A is blocked by B":
 * A cannot start until B is done or canceled. It is held in [blockedBy].
 *
 * This entity follows Domain-Driven Design principles with:
 * - Factory methods for controlled instantiation
 * - Encapsulated state with business rule enforcement
 * - Snapshot pattern for persistence
 */
class Issue private constructor(
    state: IssueSnapshot,
    private val timeProvider: TimeProvider
) {
    val id: IssueId = state.id
    val type: IssueType = state.type
    val projectId: ProjectId? = state.projectId
    val parentId: IssueId? = state.parentId
    val createdAt: Instant = state.createdAt
    val deletedAt: Instant? = state.deletedAt

    var title: String = state.title
        private set
    /** True for an issue read without its description, as graph work and lists read them. */
    var descriptionOmitted: Boolean = state.descriptionOmitted
        private set

    private var text: String? = state.description

    var description: String?
        get() {
            check(!descriptionOmitted) { "The description of this issue was not read" }
            return text
        }
        private set(value) {
            text = value
            descriptionOmitted = false
        }
    var status: IssueStatus = state.status
        private set
    var estimate: Estimate = state.estimate
        private set
    var assigneeId: String? = state.assigneeId
        private set
    var priority: Priority = state.priority
        private set

    /** Number within the project, never reused. Assigned when first saved. */
    var number: Int? = state.number
        private set

    /** Explicit order within the project; null means creation order. */
    var position: Int? = state.position
        private set

    /** Why the issue was marked blocked by hand; null when it is not. */
    var blockedReason: String? = state.blockedReason
        private set

    /** The agent session working on (or about to work on) this issue. */
    var claimedBy: String? = state.claimedBy
        private set
    var claimedAt: Instant? = state.claimedAt
        private set
    var updatedAt: Instant = state.updatedAt
        private set

    private val _blockedBy: MutableSet<IssueId> = state.blockedBy.toMutableSet()
    private val _labels: MutableSet<String> = state.labels.toMutableSet()

    val blockedBy: List<IssueId> get() = _blockedBy.toList()
    val labels: List<String> get() = _labels.sorted()

    /** Done or canceled: nothing waits for it any more. */
    val isFinished: Boolean get() = status == IssueStatus.DONE || status == IssueStatus.CANCELED

    /**
     * Updates the issue status following valid transition rules.
     */
    fun updateStatus(newStatus: IssueStatus) {
        if (!status.canTransitionTo(newStatus)) {
            throw DomainException("Cannot transition from ${status.name} to ${newStatus.name}")
        }
        setStatus(newStatus)
    }

    /**
     * Sets the status directly. Used by task operations (start, complete, reopen, roll-up),
     * which enforce their own rules.
     */
    fun setStatus(newStatus: IssueStatus) {
        status = newStatus
        updateTimestamp()
    }

    /**
     * Updates the issue title.
     */
    fun updateTitle(newTitle: String) {
        validateTitle(newTitle)
        title = newTitle
        updateTimestamp()
    }

    /**
     * Updates the issue description. Writing back what is there is always allowed.
     */
    fun updateDescription(newDescription: String?) {
        if (descriptionOmitted || newDescription != text) TextLimits.checkDescription("Issue", newDescription)
        description = newDescription
        updateTimestamp()
    }

    /**
     * Records what was done to the issue, below its description. It is never refused or cut for
     * length, so a description can end up longer than a caller may write one; the reason in a
     * note has its own limit.
     */
    fun appendNote(note: String) {
        description = listOfNotNull(description, note).joinToString("\n\n")
        updateTimestamp()
    }

    /**
     * Updates the issue assignee.
     */
    fun updateAssignee(newAssigneeId: String?) {
        if (newAssigneeId != null && newAssigneeId.length > MAX_ASSIGNEE_LENGTH) {
            throw DomainException("Assignee cannot exceed $MAX_ASSIGNEE_LENGTH characters")
        }
        assigneeId = newAssigneeId
        updateTimestamp()
    }

    fun updatePriority(newPriority: Priority) {
        priority = newPriority
        updateTimestamp()
    }

    fun updatePosition(newPosition: Int?) {
        position = newPosition
        updateTimestamp()
    }

    fun updateLabels(newLabels: Collection<String>) {
        val cleaned = newLabels.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.any { it.length > MAX_LABEL_LENGTH }) {
            throw DomainException("Labels cannot exceed $MAX_LABEL_LENGTH characters")
        }
        if (!cleaned.all(OneLine::isClean)) throw DomainException("A label ${OneLine.RULE}")
        val distinct = cleaned.toSet()
        if (distinct != _labels) TextLimits.checkLabels(distinct.size)
        _labels.clear()
        _labels.addAll(distinct)
        updateTimestamp()
    }

    fun block(reason: String) {
        if (reason.isBlank()) {
            throw DomainException("A reason is required to mark an issue blocked")
        }
        TextLimits.checkReason(reason.trim())
        blockedReason = reason.trim()
        updateTimestamp()
    }

    fun unblock() {
        blockedReason = null
        updateTimestamp()
    }

    fun claim(session: String) {
        claimedBy = session
        claimedAt = timeProvider.now()
    }

    /** Keeps the claim under another name, as last alive at [since]. */
    fun moveClaim(session: String, since: Instant) {
        claimedBy = session
        claimedAt = since
    }

    /**
     * The claiming session went away with the work unfinished. It holds nothing any more, but
     * the claim is remembered so that the task is offered first.
     */
    fun interruptClaim() {
        claimedAt = null
    }

    /** True after [interruptClaim], until someone claims or releases the issue. */
    val isInterrupted: Boolean get() = claimedBy != null && claimedAt == null

    fun releaseClaim() {
        claimedBy = null
        claimedAt = null
    }

    /** Called once by the repository when the issue is first stored. */
    fun assignNumber(newNumber: Int) {
        check(number == null) { "Issue already has a number" }
        number = newNumber
    }

    /**
     * Sets the estimate for this issue.
     */
    fun setEstimate(newEstimate: Estimate) {
        // Validate estimate is appropriate for issue type
        when (type) {
            IssueType.EPIC -> {
                if (newEstimate.hasValue()) {
                    throw DomainException("Epics cannot have estimates")
                }
            }
            IssueType.STORY -> {
                // Stories can have estimates when they have no subtasks
                // This would require checking for subtasks in a full implementation
            }
            IssueType.SUBTASK -> {
                if (!newEstimate.hasValue()) {
                    throw DomainException("Subtasks must have estimates")
                }
            }
        }

        estimate = newEstimate
        updateTimestamp()
    }

    /**
     * Adds an issue that blocks this one.
     */
    fun addBlockedBy(blockerId: IssueId) {
        if (blockerId == id) {
            throw DomainException("Issue cannot be blocked by itself")
        }
        _blockedBy.add(blockerId)
        updateTimestamp()
    }

    /**
     * Removes a blocking issue.
     */
    fun removeBlockedBy(blockerId: IssueId) {
        _blockedBy.remove(blockerId)
        updateTimestamp()
    }

    /**
     * True when the issue has blockers or is marked blocked. Whether those blockers are
     * finished is a question for [io.spiralhouse.cycletime.domain.services.TaskGraph].
     */
    fun isBlocked(): Boolean = _blockedBy.isNotEmpty() || blockedReason != null

    /**
     * Checks if this issue can be estimated based on its type.
     */
    fun canBeEstimated(): Boolean = when (type) {
        IssueType.EPIC -> false
        IssueType.STORY -> true // In real implementation, would check for subtasks
        IssueType.SUBTASK -> true
    }

    /**
     * Validates hierarchy rules for this issue.
     */
    fun validateHierarchy(parentType: IssueType?) {
        if (!type.canHaveParent(parentType)) {
            val parentName = parentType?.name ?: "no parent"
            throw DomainException("${type.name} cannot have parent of type $parentName")
        }
    }

    /**
     * Creates an immutable snapshot of the current issue state.
     */
    fun toSnapshot(): IssueSnapshot {
        return IssueSnapshot(
            id = id,
            title = title,
            description = text,
            type = type,
            status = status,
            parentId = parentId,
            projectId = projectId,
            estimate = estimate,
            assigneeId = assigneeId,
            blockedBy = blockedBy,
            createdAt = createdAt,
            updatedAt = updatedAt,
            deletedAt = deletedAt,
            priority = priority,
            number = number,
            position = position,
            labels = labels,
            blockedReason = blockedReason,
            claimedBy = claimedBy,
            claimedAt = claimedAt,
            descriptionOmitted = descriptionOmitted
        )
    }

    private fun updateTimestamp() {
        updatedAt = timeProvider.now()
    }

    companion object {
        private const val MAX_TITLE_LENGTH = 255
        private const val MAX_LABEL_LENGTH = 100
        private const val MAX_ASSIGNEE_LENGTH = 100

        /**
         * Factory method to create a new Issue.
         */
        fun create(
            title: String,
            description: String?,
            type: IssueType,
            parentId: IssueId? = null,
            projectId: ProjectId? = null,
            timeProvider: TimeProvider?
        ): Issue {
            requireNotNull(timeProvider) { "TimeProvider cannot be null" }
            validateTitle(title)
            TextLimits.checkDescription("Issue", description)

            // Validate hierarchy - deferred full validation to application layer
            // The domain entity performs basic validation only. Full hierarchy validation
            // (e.g., verifying parent types) requires repository access and should be
            // implemented in the application service layer where cross-aggregate
            // validation can be performed.
            //
            // Current validation:
            // - Epics cannot have parents (enforced here)
            // - Subtasks should have parents (recommendation, not enforced)
            // - Stories can optionally have Epic parents (not enforced here)
            if (parentId != null && type == IssueType.EPIC) {
                throw DomainException("Epics cannot have parents")
            }

            val now = timeProvider.now()
            return Issue(
                IssueSnapshot(
                    id = IssueId.generate(),
                    title = title,
                    description = description,
                    type = type,
                    status = IssueStatus.BACKLOG,
                    parentId = parentId,
                    projectId = projectId,
                    estimate = Estimate.none(),
                    assigneeId = null,
                    blockedBy = emptyList(),
                    createdAt = now,
                    updatedAt = now
                ),
                timeProvider
            )
        }

        /**
         * Reconstitutes an Issue from a snapshot.
         */
        fun fromSnapshot(
            snapshot: IssueSnapshot,
            timeProvider: TimeProvider?
        ): Issue {
            requireNotNull(timeProvider) { "TimeProvider cannot be null" }

            return Issue(snapshot, timeProvider)
        }

        private fun validateTitle(title: String) {
            when {
                title.isBlank() -> {
                    throw DomainException("Issue title cannot be empty")
                }
                !OneLine.isClean(title) -> {
                    throw DomainException("Issue title ${OneLine.RULE}")
                }
                title.length > MAX_TITLE_LENGTH -> {
                    throw DomainException("Issue title cannot exceed $MAX_TITLE_LENGTH characters")
                }
            }
        }
    }
}
