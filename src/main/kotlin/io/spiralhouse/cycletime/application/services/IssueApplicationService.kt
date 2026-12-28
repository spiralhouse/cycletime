package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.domain.TextLimits
import io.spiralhouse.cycletime.domain.exceptions.RefusedException
import io.spiralhouse.cycletime.application.commands.*
import io.spiralhouse.cycletime.application.context.McpSession
import io.spiralhouse.cycletime.application.context.currentCaller
import io.spiralhouse.cycletime.application.dto.*
import io.spiralhouse.cycletime.application.exceptions.*
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.exceptions.DomainException
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.Takeover
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.*
import io.spiralhouse.cycletime.infrastructure.persistence.queries.HierarchyQueries
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import kotlinx.datetime.Instant
import java.util.UUID

/** What finishing an issue changed. */
data class Completion(
    val board: Board,
    val issue: Issue,
    val parentsDone: List<Issue> = emptyList(),
    /** Tasks that became ready because of this. */
    val unblocked: List<Issue> = emptyList(),
    val canceled: List<Issue> = emptyList(),
    /** Said when this took a task from another session of the same person. */
    val takenOver: List<String> = emptyList()
)

data class Started(val board: Board, val issue: Issue, val takenOver: List<String>)

/** Which issues to list; null or empty means "any". */
data class IssueFilter(
    val projectId: ProjectId? = null,
    val statuses: Set<IssueStatus> = emptySet(),
    val type: IssueType? = null,
    val priority: Priority? = null,
    val assigneeId: String? = null,
    val parentId: IssueId? = null,
    val label: String? = null,
    val text: String? = null,
    val readyOnly: Boolean = false,
    val includeDeleted: Boolean = false
)

/** @property total how many issues match, however many of them [issues] are */
data class IssuePage(val board: Board, val issues: List<Issue>, val more: Boolean, val total: Int)

/**
 * Creating, changing and querying issues.
 *
 * Every change runs under one lock and in one transaction: it checks the whole task graph
 * (no cycles, no finishing blocked work), then keeps parents in step with their children.
 */
class IssueApplicationService(
    private val issueRepository: IssueRepository,
    private val projectRepository: ProjectRepository,
    private val unitOfWork: UnitOfWork,
    private val timeProvider: TimeProvider,
    private val agentState: AgentStateRepository? = null
) : ApplicationServiceBase() {

    // ================================================================================
    // CRUD Operations
    // ================================================================================

    /**
     * Creates an issue. It inherits its parent's project, and reopens a finished parent.
     *
     * @throws HierarchyViolationException if the type does not fit under the parent
     * @throws CircularDependencyException if its blockers would make it wait for itself
     */
    suspend fun createIssue(command: CreateIssueCommand): IssueDto = write { work ->
        requireProject(command.projectId)
        val parent = command.parentId?.let { work.get(it) }
        validateHierarchy(command.type, parent?.type)

        val issue = Issue.create(
            title = command.title,
            description = command.description,
            type = command.type,
            parentId = command.parentId,
            projectId = command.projectId ?: parent?.projectId,
            timeProvider = timeProvider
        )
        command.estimate?.let { issue.setEstimate(it) }
        command.assigneeId?.let { issue.updateAssignee(it) }
        command.priority?.let { issue.updatePriority(it) }
        command.position?.let { issue.updatePosition(it) }
        if (command.labels.isNotEmpty()) issue.updateLabels(command.labels)
        command.blockedBy.forEach { issue.addBlockedBy(work.get(it).id) }

        work.put(issue)
        if (command.blockedBy.isNotEmpty() || command.parentId != null) work.requireNoCycle(issue)
        work.rollUp(issue.parentId)
        IssueDto.fromIssue(issue)
    }

    /**
     * Creates several issues at once, all or nothing. Items refer to each other by [NewIssue.ref];
     * references to existing issues may be keys or ids.
     *
     * @return the new issues in the order given
     */
    suspend fun createIssues(projectId: ProjectId, items: List<NewIssue>): Pair<Board, List<Issue>> {
        if (items.isEmpty()) throw ValidationException("items is empty")
        val refs = items.mapNotNull { it.ref }
        if (refs.size != refs.toSet().size) throw ValidationException("Each ref must be used once")
        val indexOfRef = items.withIndex().filter { it.value.ref != null }.associate { it.value.ref!! to it.index }

        val created = write { work ->
            requireProject(projectId)
            val made = arrayOfNulls<Issue>(items.size)

            // Parents first (and so numbered first), otherwise in the order given.
            suspend fun make(index: Int, path: Set<Int>): Issue {
                made[index]?.let { return it }
                if (index in path) throw CircularDependencyException("Items are each other's parents")
                val item = items[index]
                val parent = item.parent?.let { ref ->
                    indexOfRef[ref]?.let { make(it, path + index) } ?: work.get(lookUp(ref))
                }
                val type = item.type ?: childType(parent?.type)
                validateHierarchy(type, parent?.type)
                val issue = Issue.create(item.title, item.description, type, parent?.id, projectId, timeProvider)
                item.estimate?.let { issue.setEstimate(it) }
                item.assigneeId?.let { issue.updateAssignee(it) }
                item.priority?.let { issue.updatePriority(it) }
                if (item.labels.isNotEmpty()) issue.updateLabels(item.labels)
                work.put(issue)
                // Stored now so that it has a number; blockers follow once every item exists.
                issueRepository.save(issue)
                made[index] = issue
                return issue
            }
            val issues = items.indices.map { make(it, emptySet()) }

            items.zip(issues).forEach { (item, issue) ->
                item.blockedBy.forEach { ref ->
                    val blocker = indexOfRef[ref]?.let { issues[it] } ?: work.get(lookUp(ref))
                    issue.addBlockedBy(blocker.id)
                    work.put(issue)
                }
            }
            issues.filter { it.blockedBy.isNotEmpty() || it.parentId != null }.forEach { work.requireNoCycle(it) }
            issues.map { it.parentId }.distinct().forEach { work.rollUp(it) }
            issues
        }
        return board() to created
    }

    /** The type of an issue whose caller did not say: one level below its parent. */
    fun childType(parent: IssueType?): IssueType = when (parent) {
        null -> IssueType.STORY
        IssueType.EPIC -> IssueType.STORY
        IssueType.STORY -> IssueType.SUBTASK
        IssueType.SUBTASK -> throw ValidationException("A subtask cannot have children")
    }

    suspend fun getIssueIncludingDeleted(issueId: IssueId): IssueDto? = unitOfWork.execute {
        issueRepository.findIncludingDeleted(issueId)?.let { IssueDto.fromIssue(it) }
    }

    /**
     * Retrieves an issue by its unique identifier.
     *
     * @return IssueDto if found, null otherwise
     */
    suspend fun getIssue(issueId: IssueId): IssueDto? {
        return unitOfWork.execute {
            issueRepository.findById(issueId)?.let { issue ->
                IssueDto.fromIssue(issue)
            }
        }
    }

    /**
     * Applies every field of the command, or none.
     *
     * @throws IssueNotFoundException if the issue or a blocker does not exist
     * @throws CircularDependencyException if the new blockers or parent would form a cycle
     * @throws BusinessRuleViolationException if the status change is not allowed now
     */
    suspend fun updateIssue(
        command: UpdateIssueCommand,
        onTakeover: (List<String>) -> Unit = {}
    ): IssueDto = write { work ->
        var issue = work.get(command.id)
        val caller = currentCaller()
        if (command.status != null && command.status != IssueStatus.IN_PROGRESS && !command.force) {
            work.requireNotTakenAway(issue, "change")
        }
        if (command.expectedStatus != null && command.expectedStatus != issue.status) {
            throw StatusChangeRefusedException(
                "${work.name(issue)} was not changed: it moved to " +
                    "${issue.status.getDisplayName().lowercase()} in the meantime."
            )
        }

        val clearParent = IssueField.PARENT in command.clear
        val moved = (command.parentId != null && command.parentId != issue.parentId) ||
            (clearParent && issue.parentId != null)
        val oldParent = issue.parentId
        if (moved) issue = work.reparent(issue, command.parentId)

        command.title?.let { issue.updateTitle(it) }
        command.description?.let { issue.updateDescription(it) }
        command.estimate?.let { issue.setEstimate(it) }
        command.assigneeId?.let { issue.updateAssignee(it) }
        command.priority?.let { issue.updatePriority(it) }
        command.position?.let { issue.updatePosition(it) }
        command.labels?.let { issue.updateLabels(it) }
        if (IssueField.DESCRIPTION in command.clear) issue.updateDescription(null)
        if (IssueField.ESTIMATE in command.clear) issue.setEstimate(Estimate.none())
        if (IssueField.ASSIGNEE in command.clear) issue.updateAssignee(null)
        if (IssueField.POSITION in command.clear) issue.updatePosition(null)

        command.removeBlockedBy.forEach { issue.removeBlockedBy(it) }
        val added = command.addBlockedBy.filter { it !in issue.blockedBy }
        added.forEach { issue.addBlockedBy(work.get(it).id) }
        work.put(issue)
        if (added.isNotEmpty() || moved) work.requireNoCycle(issue)

        command.status?.takeIf { it != issue.status }?.let {
            work.changeStatus(issue, it, command.force, command.reason, caller, command.forceHoldOnly)
        }
        work.rollUp(oldParent.takeIf { moved })
        work.rollUp(issue.parentId)
        onTakeover(work.takenOver)
        IssueDto.fromIssue(issue)
    }

    // ================================================================================
    // Working on issues
    // ================================================================================

    /**
     * Marks a task in progress and claims it for the calling session.
     *
     * @param force start although blockers are open or another session holds it; needs [reason]
     */
    suspend fun startIssue(id: IssueId, force: Boolean = false, reason: String? = null): Started {
        val (issue, takenOver) = write { work ->
            val issue = work.get(id)
            val graph = work.graph()
            if (!graph.isLeaf(issue)) {
                val open = graph.children(issue).filter { !it.isFinished }.sortedWith(TaskGraph.projectOrder)
                throw BusinessRuleViolationException(
                    "${work.name(issue)} has subtasks; start one of them: ${work.names(open)}"
                )
            }
            if (issue.isFinished) {
                throw BusinessRuleViolationException(
                    "${work.name(issue)} is ${issue.status.name.lowercase()}. " +
                        "To reopen it, set status todo with issue_update_issue"
                )
            }
            work.changeStatus(issue, IssueStatus.IN_PROGRESS, force, reason, currentCaller())
            work.rollUp(issue.parentId)
            issue to work.takenOver
        }
        return Started(board(), issue, takenOver)
    }

    /**
     * Marks an issue done. Refused while a blocker is open or children are unfinished, unless
     * forced with a reason; forcing a parent cancels its unfinished children.
     */
    suspend fun completeIssue(id: IssueId, force: Boolean = false, reason: String? = null): Completion =
        write { work ->
            val issue = work.get(id)
            val before = work.graph()
            val readyBefore = before.byId.values.filter { before.isReady(it) }.map { it.id }.toSet()
            val openBefore = before.byId.values.filter { !it.isFinished }.map { it.id }.toSet()
            if (!force) work.requireNotTakenAway(issue, "complete")
            when (issue.status) {
                IssueStatus.DONE -> Completion(work.board(), issue)
                IssueStatus.CANCELED -> throw BusinessRuleViolationException(
                    "${work.name(issue)} was canceled. Reopen it first (issue_update_issue status todo)"
                )
                else -> {
                    work.changeStatus(issue, IssueStatus.DONE, force, reason, currentCaller())
                    val parents = work.rollUp(issue.parentId)
                    val after = work.graph()
                    Completion(
                        board = work.board(),
                        issue = issue,
                        parentsDone = parents.filter { it.status == IssueStatus.DONE && it.id in openBefore },
                        unblocked = after.byId.values
                            .filter { it.id !in readyBefore && it.id != issue.id && after.isReady(it) }
                            .sortedWith(TaskGraph.projectOrder),
                        canceled = after.byId.values
                            .filter { it.status == IssueStatus.CANCELED && it.id in openBefore }
                            .sortedWith(TaskGraph.projectOrder),
                        takenOver = work.takenOver
                    )
                }
            }
        }

    /** Marks an issue blocked: by other issues ([blockers]), for a [reason], or both. */
    suspend fun blockIssue(id: IssueId, reason: String?, blockers: List<IssueId> = emptyList()): Pair<Board, Issue> {
        if (reason.isNullOrBlank() && blockers.isEmpty()) {
            throw ValidationException("Say why: give a reason, or the blocking issues in by")
        }
        val issue = write { work ->
            val issue = work.get(id)
            work.requireNotTakenAway(issue, "block")
            blockers.forEach { issue.addBlockedBy(work.get(it).id) }
            reason?.takeIf { it.isNotBlank() }?.let { issue.block(it) }
            // Another session's hold stays: blocking and unblocking must not free its task.
            if (work.heldByOthersAmong(listOf(issue)).isEmpty()) issue.releaseClaim()
            work.put(issue)
            if (blockers.isNotEmpty()) work.requireNoCycle(issue)
            issue
        }
        return board() to issue
    }

    /** Lifts the blocked mark, or with [blockers] removes those blocking issues. */
    suspend fun unblockIssue(id: IssueId, blockers: List<IssueId> = emptyList()): Pair<Board, Issue> {
        val issue = write { work ->
            val issue = work.get(id)
            work.requireNotTakenAway(issue, "unblock")
            if (blockers.isEmpty()) issue.unblock() else blockers.forEach { issue.removeBlockedBy(it) }
            work.put(issue)
            issue
        }
        return board() to issue
    }

    /**
     * Soft-deletes an issue and its descendants; with [keepChildren] the children are detached
     * first and survive. Deleting a deleted issue succeeds. A task that another live session
     * holds, or one above it, is deleted only with [force] and a [reason].
     *
     * @throws IssueNotFoundException if the issue never existed
     * @throws StatusChangeRefusedException if the task is held and [force] is not set
     */
    suspend fun deleteIssue(
        issueId: IssueId,
        keepChildren: Boolean = false,
        force: Boolean = false,
        reason: String? = null
    ) {
        graphLock.withLock {
            unitOfWork.execute {
                val existing = issueRepository.findIncludingDeleted(issueId)
                    ?: throw IssueNotFoundException(issueId)
                if (existing.deletedAt == null) {
                    Work().requireNotHeld(existing, withDescendants = !keepChildren, force, reason)
                    if (keepChildren) {
                        issueRepository.findByParent(issueId).forEach {
                            val detached = it.toSnapshot().copy(parentId = null, updatedAt = timeProvider.now())
                            issueRepository.save(Issue.fromSnapshot(detached, timeProvider))
                        }
                    }
                    issueRepository.softDelete(issueId)
                    existing.parentId?.let { parent ->
                        val work = Work()
                        work.rollUp(parent)
                        work.save()
                    }
                }
            }
        }
    }

    /**
     * Restores a soft-deleted issue (not its children). Restoring a live issue succeeds.
     *
     * @throws IssueNotFoundException if the issue never existed
     * @throws IllegalStateException if the parent is still deleted
     */
    suspend fun restoreIssue(id: IssueId): IssueDto = graphLock.withLock {
        unitOfWork.execute {
            val issue = issueRepository.findIncludingDeleted(id)
                ?: throw IssueNotFoundException(id)

            val project = issue.projectId?.let { projectRepository.findIncludingDeleted(it) }
            if (project?.deletedAt != null) {
                throw RefusedException(
                    "Cannot restore this issue: its project '${project.name}' (${project.key}) is deleted. " +
                        "Restore the project first with project_restore_project"
                )
            }

            if (issue.parentId != null && isParentDeleted(issue.parentId)) {
                throw RefusedException(
                    "Cannot restore issue ${issue.id.value} - parent ${issue.parentId.value} is still deleted. " +
                        "Restore parent issue first before restoring this child issue."
                )
            }

            issueRepository.restore(id)
            val restored = issueRepository.findById(id) ?: throw IssueNotFoundException(id)

            if (issue.deletedAt != null) {
                val work = Work()
                work.put(restored)
                work.requireNoCycle(restored)
                work.rollUp(restored.parentId)
                work.save()
            }
            IssueDto.fromIssue(restored)
        }
    }

    // ================================================================================
    // Hierarchy Operations
    // ================================================================================

    /**
     * Moves an issue under another parent, taking that parent's project.
     *
     * @throws HierarchyViolationException if the move violates the hierarchy rules
     */
    suspend fun moveIssue(command: MoveIssueCommand): IssueDto = write { work ->
        val issue = work.get(command.issueId)
        val moved = work.reparent(issue, command.newParentId)
        work.requireNoCycle(moved)
        work.rollUp(issue.parentId)
        work.rollUp(moved.parentId)
        IssueDto.fromIssue(moved)
    }

    /**
     * Gets the complete hierarchy for an issue (including all descendants).
     *
     * @param issueId The root issue ID
     * @return IssueHierarchyDto representing the complete hierarchy
     * @throws io.spiralhouse.cycletime.application.exceptions.IssueNotFoundException if the issue doesn't exist
     */
    suspend fun getIssueHierarchy(issueId: IssueId): IssueHierarchyDto {
        return unitOfWork.execute {
            val issue = findIssueOrThrow(issueId)

            buildHierarchy(issue)
        }
    }

    /**
     * Gets the extended hierarchy information for an issue.
     * Returns the issue with its parent, direct children, and total descendant count.
     *
     * @param issueId The issue ID
     * @return IssueHierarchyExtendedDto representing the extended hierarchy
     * @throws io.spiralhouse.cycletime.application.exceptions.IssueNotFoundException if the issue doesn't exist
     * The issue comes in full; its parent, and one page of its children, without descriptions.
     */
    suspend fun getIssueHierarchyExtended(issueId: IssueId, page: ListPage = ListPage()): IssueHierarchyExtendedDto {
        return unitOfWork.execute {
            val issue = findIssueOrThrow(issueId)

            val parent = issue.parentId?.let { parentId ->
                issueRepository.findById(parentId)
            }

            val children = issueRepository.page(
                IssueQuery(projectId = null, parentId = issue.id, offset = page.offset, limit = page.limit)
            )
            // Use optimized query to avoid N+1 problem
            val totalDescendants = HierarchyQueries.countDescendantsOptimized(issue.id)

            IssueHierarchyExtendedDto.fromIssueWithParentAndChildren(
                issue = issue,
                parent = parent,
                children = children.items,
                totalDescendants = totalDescendants,
                totalChildren = children.total
            )
        }
    }

    private suspend fun buildHierarchy(issue: Issue): IssueHierarchyDto {
        val children = issueRepository.findByParent(issue.id)
        val childHierarchies = children.map { child -> buildHierarchy(child) }

        return IssueHierarchyDto.fromIssueWithChildren(
            issue = issue,
            childHierarchies = childHierarchies
        )
    }


    /**
     * Lists all direct children of a parent issue.
     *
     * @param parentId The parent issue ID
     * @return List of IssueDto representing direct children
     */
    suspend fun listChildren(parentId: IssueId): List<IssueDto> {
        return unitOfWork.execute {
            val children = issueRepository.findByParent(parentId)
            children.map { issue -> IssueDto.fromIssue(issue) }
        }
    }

    // ================================================================================
    // Blockers
    // ================================================================================

    /**
     * Records that another issue blocks this one.
     *
     * @throws CircularDependencyException if the two would end up waiting for each other
     */
    suspend fun addBlocker(command: AddBlockerCommand): IssueDto = write { work ->
        val issue = work.get(command.issueId)
        val blocker = work.get(command.blockerId)
        val isNew = blocker.id !in issue.blockedBy
        issue.addBlockedBy(blocker.id)
        work.put(issue)
        if (isNew && work.graph().isOnCycle(issue.id)) {
            throw CircularDependencyException(command.issueId, command.blockerId)
        }
        IssueDto.fromIssue(issue)
    }

    suspend fun removeBlocker(command: RemoveBlockerCommand): IssueDto = write { work ->
        val issue = work.get(command.issueId)
        issue.removeBlockedBy(command.blockerId)
        work.put(issue)
        IssueDto.fromIssue(issue)
    }

    // ================================================================================
    // Status Operations
    // ================================================================================

    /**
     * Updates issue status along the allowed transitions.
     *
     * @throws InvalidStatusTransitionException if the transition is not allowed
     * @throws BusinessRuleViolationException if blockers are still open
     */
    suspend fun updateStatus(command: UpdateIssueStatusCommand): IssueDto = write { work ->
        val issue = work.get(command.issueId)
        if (!issue.status.canTransitionTo(command.newStatus)) {
            val cause = DomainException("Cannot transition from ${issue.status.name} to ${command.newStatus.name}")
            throw InvalidStatusTransitionException(issue.status, command.newStatus, cause)
        }
        work.changeStatus(issue, command.newStatus, command.force, command.reason, caller = null)
        work.rollUp(issue.parentId)
        IssueDto.fromIssue(issue)
    }

    /**
     * Gets all issues with a specific status.
     *
     * @param status The status to filter by
     * @return List of IssueDto matching the status
     */
    suspend fun getIssuesByStatus(status: IssueStatus): List<IssueDto> {
        return unitOfWork.execute {
            val issues = issueRepository.findByStatus(status)
            issues.map { issue -> IssueDto.fromIssue(issue) }
        }
    }

    // ================================================================================
    // Query Operations
    // ================================================================================

    /** One page of the live issues, of one project or of all, without descriptions. */
    suspend fun listIssues(page: ListPage = ListPage(), projectId: ProjectId? = null): IssueListDto {
        return unitOfWork.execute {
            val shown = issueRepository.page(IssueQuery(projectId, offset = page.offset, limit = page.limit))
            IssueListDto.fromIssues(shown.items, shown.total)
        }
    }

    suspend fun listDeletedIssues(): IssueListDto {
        return unitOfWork.execute {
            IssueListDto.fromIssues(issueRepository.findDeletedOutlines())
        }
    }

    suspend fun getIssuesByProject(projectId: ProjectId, page: ListPage = ListPage()): IssueListDto =
        listIssues(page, projectId)

    /**
     * Gets all issues assigned to a specific user.
     *
     * @param assigneeId The assignee ID to filter by
     * @return List of IssueDto assigned to the user
     */
    suspend fun getIssuesByAssignee(assigneeId: String): List<IssueDto> {
        return unitOfWork.execute {
            val issues = issueRepository.findByAssignee(assigneeId)
            issues.map { issue -> IssueDto.fromIssue(issue) }
        }
    }

    /**
     * Gets all issues of a specific type.
     *
     * @param type The issue type to filter by
     * @return List of IssueDto of the specified type
     */
    suspend fun getIssuesByType(type: IssueType): List<IssueDto> {
        return unitOfWork.execute {
            val issues = issueRepository.findByType(type)
            issues.map { issue -> IssueDto.fromIssue(issue) }
        }
    }

    // ================================================================================
    // Private Helper Methods
    // ================================================================================

    /**
     * Finds an issue by ID or throws IssueNotFoundException.
     * Reduces duplication of the common find-or-throw pattern.
     *
     * @param issueId The ID of the issue to find
     * @return The found Issue
     * @throws IssueNotFoundException if the issue doesn't exist
     */
    private suspend fun findIssueOrThrow(issueId: IssueId): Issue {
        return issueRepository.findById(issueId)
            ?: throw IssueNotFoundException(issueId)
    }

    /**
     * Validates hierarchy rules between child and parent issue types.
     *
     * ## Hierarchy Rules:
     * - **Epic**: Cannot have any parent (top-level only)
     * - **Story**: Can have Epic parent or no parent (orphaned stories allowed)
     * - **Subtask**: MUST have Story parent (orphaned subtasks NOT allowed)
     *
     * Note: The application layer enforces strict hierarchy for Subtasks to maintain
     * data integrity and prevent orphaned work items. Stories can be orphaned to allow
     * flexible workflow organization. Invalid parent types are always rejected
     * (e.g., Epic with Epic parent, Story with Subtask parent).
     *
     * @param childType The type of the child issue
     * @param parentType The type of the parent issue (null if no parent)
     * @throws HierarchyViolationException if the hierarchy rules are violated
     */
    private fun validateHierarchy(childType: IssueType, parentType: IssueType?) {
        val isValid = when (childType) {
            IssueType.EPIC -> {
                // Epics cannot have any parent
                parentType == null
            }
            IssueType.STORY -> {
                // Stories can have no parent or an Epic parent only
                parentType == null || parentType == IssueType.EPIC
            }
            IssueType.SUBTASK -> {
                // Subtasks MUST have a Story parent (not null, not Epic)
                parentType == IssueType.STORY
            }
        }

        if (!isValid) {
            throw HierarchyViolationException(childType, parentType)
        }
    }

    /**
     * Checks if a parent issue is soft-deleted.
     *
     * This method determines if a parent exists but is currently in a deleted state.
     * It uses two repository queries to differentiate between:
     * - Parent doesn't exist at all (might have been hard-deleted previously)
     * - Parent exists but is soft-deleted (exists in findIncludingDeleted but not findById)
     *
     * @param parentId The ID of the parent issue to check
     * @return true if parent exists and is soft-deleted, false if parent doesn't exist or is active
     */
    private suspend fun isParentDeleted(parentId: IssueId): Boolean {
        val parentIncludingDeleted = issueRepository.findIncludingDeleted(parentId)
            ?: return false // Parent doesn't exist at all (might have been hard-deleted previously)
        return issueRepository.findById(parentId) == null // Exists but deleted
    }

    // ================================================================================
    // Lookup
    // ================================================================================

    /** The id behind a key such as ACME-12, or behind an id. Deleted issues resolve too. */
    suspend fun resolveId(ref: String): IssueId = unitOfWork.execute { lookUp(ref) }

    /** The live issues with what is needed to name them. */
    suspend fun board(): Board = unitOfWork.execute { readBoard() }

    suspend fun prefixes(): Map<ProjectId, String> = unitOfWork.execute { readPrefixes() }

    /** How many live issues the project has, without reading them. */
    suspend fun issueCount(projectId: ProjectId): Int = unitOfWork.execute {
        issueRepository.issueCounts(listOf(projectId)).getValue(projectId)
    }

    // The read* and lookUp helpers run in the caller's transaction.

    private suspend fun lookUp(ref: String): IssueId {
        val value = ref.trim()
        if (runCatching { UUID.fromString(value) }.isSuccess) return IssueId.fromString(value)
        val number = value.substringAfterLast('-', "").toIntOrNull()
        val issue = number?.let {
            val project = projectRepository.findByKey(value.substringBeforeLast('-'))
            project?.let { found -> issueRepository.findByNumber(found.id, number) }
        }
        return issue?.id ?: throw ValidationException("No issue '$value'. Use a key like ACME-12, or an id")
    }

    private suspend fun readBoard(): Board = Board(TaskGraph(issueRepository.findOutlines()), readPrefixes())

    private suspend fun readPrefixes(): Map<ProjectId, String> = projectRepository.keys()

    /**
     * Which of these issues other live sessions hold, with a note for each. Held issues are
     * not offered to the caller, so they do not count as ready for it.
     */
    suspend fun heldElsewhere(issues: Collection<Issue>): Map<IssueId, String> {
        val caller = currentCaller()
        return unitOfWork.execute {
            heldByOthers(issues, caller, agentState, timeProvider).mapValues { it.value.note }
        }
    }

    /** Matching issues in project order, at most [limit], starting after the issue [after]. */
    suspend fun search(filter: IssueFilter, limit: Int, after: IssueId? = null): IssuePage = unitOfWork.execute {
        val board = readBoard()
        val source = if (filter.includeDeleted) {
            board.graph.byId.values + issueRepository.findDeletedOutlines()
        } else {
            board.graph.byId.values
        }
        val ordered = source
            .filter { filter.projectId == null || it.projectId == filter.projectId }
            .sortedWith(compareBy<Issue> { it.projectId?.value }.then(TaskGraph.projectOrder))
        val start = after?.let { cursor ->
            val index = ordered.indexOfFirst { it.id == cursor }
            if (index < 0) throw ValidationException("Unknown cursor")
            index + 1
        } ?: 0
        val held = if (filter.readyOnly) {
            heldByOthers(ordered, currentCaller(), agentState, timeProvider)
        } else {
            emptyMap()
        }
        val described = filter.text?.let { issueRepository.descriptionsContaining(filter.projectId, it) }.orEmpty()
        val all = ordered.withIndex()
            .filter { (_, it) -> it.id !in held && matches(it, filter, board.graph, described) }
        val matching = all.asSequence().filter { it.index >= start }.map { it.value }.take(limit + 1).toList()
        IssuePage(board, matching.take(limit), matching.size > limit, all.size)
    }

    /** @param described the issues whose description contains the text looked for */
    private fun matches(issue: Issue, filter: IssueFilter, graph: TaskGraph, described: Set<IssueId>): Boolean =
        (filter.statuses.isEmpty() || issue.status in filter.statuses) &&
            (filter.type == null || issue.type == filter.type) &&
            (filter.priority == null || issue.priority == filter.priority) &&
            (filter.assigneeId == null || issue.assigneeId == filter.assigneeId) &&
            (filter.parentId == null || issue.parentId == filter.parentId) &&
            (filter.label == null || issue.labels.any { it.equals(filter.label, ignoreCase = true) }) &&
            (filter.text == null || issue.title.contains(filter.text, ignoreCase = true) || issue.id in described) &&
            (!filter.readyOnly || graph.isReady(issue))

    // ================================================================================
    // Changing the graph
    // ================================================================================

    private suspend fun requireProject(projectId: ProjectId?) {
        if (projectId != null && projectRepository.findById(projectId) == null) {
            throw ProjectNotFoundException(projectId)
        }
    }

    private suspend fun <T> write(change: suspend (Work) -> T): T = graphLock.withLock {
        unitOfWork.execute {
            val work = Work()
            val result = change(work)
            work.save()
            result
        }
    }

    /**
     * The live issues being changed; [save] writes back those that were [put].
     *
     * The rest of the backlog is read only when a change has consequences to check (blockers,
     * parents, a status), so that adding a plain issue costs the same however many there are.
     */
    private inner class Work {
        private val issues = LinkedHashMap<IssueId, Issue>()
        private var complete = false
        private val touched = LinkedHashSet<IssueId>()

        /** What this change took from other sessions of the caller's person, to be told. */
        val takenOver = mutableListOf<String>()

        /**
         * Stops a session from changing a task that another one of the same person has taken from
         * it. Starting the task takes it back.
         */
        suspend fun requireNotTakenAway(issue: Issue, verb: String) {
            val caller = currentCaller()
            if (issue.claimedBy == caller) return
            val takeover = agentState?.takeover(issue.id, caller) ?: return
            val who = listOfNotNull(takeover.program, ago(takeover.at)).joinToString(", ")
            throw StatusChangeRefusedException(
                "Cannot $verb ${name(issue)}: another session of yours took it over ($who)" +
                    (if (issue.isFinished) " and has finished it" else "") + ". Nothing was changed.",
                if (issue.isFinished) {
                    " To change it all the same, pass force=true with a reason"
                } else {
                    " To go on with it yourself, start it with issue_start_issue first"
                }
            )
        }

        private fun ago(at: Instant): String {
            val minutes = (timeProvider.now() - at).inWholeMinutes
            return if (minutes < 1) "just now" else "$minutes min ago"
        }

        /** Notes for both sides that [from] no longer has these tasks. */
        private suspend fun takeOver(from: Map<IssueId, Hold>) {
            val program = coroutineContext[McpSession]?.program
            from.forEach { (id, hold) ->
                val old = listOfNotNull(agentState?.program(hold.session), "last heard ${ago(hold.lastHeard)}")
                takenOver += "${name(get(id))} taken over from another session of yours (${old.joinToString(", ")})"
                agentState?.recordTakeover(id, hold.session, Takeover(program, timeProvider.now()))
            }
        }

        /** Every live issue, as changed so far. */
        suspend fun graph(): TaskGraph {
            if (!complete) {
                issueRepository.findOutlines().forEach { issues.putIfAbsent(it.id, it) }
                complete = true
            }
            return TaskGraph(issues.values)
        }

        suspend fun board(): Board = Board(graph(), readPrefixes())

        suspend fun name(issue: Issue): String = board().key(issue)

        suspend fun names(list: List<Issue>): String =
            board().keys(list.take(MAX_NAMED)).joinToString(", ") + andMore(list.size)

        private fun andMore(size: Int): String = if (size > MAX_NAMED) " and ${size - MAX_NAMED} more" else ""

        /**
         * A live issue, in full unless it was changed as part of the graph. To have a change to it
         * saved, [put] it.
         */
        suspend fun get(id: IssueId): Issue {
            val known = issues[id]
            if (known != null && (!known.descriptionOmitted || id in touched)) return known
            return issueRepository.findById(id)?.also { issues[id] = it } ?: throw IssueNotFoundException(id)
        }

        fun put(issue: Issue) {
            issues[issue.id] = issue
            touched.add(issue.id)
        }

        suspend fun save() {
            touched.forEach { id -> issueRepository.save(issues.getValue(id)) }
        }

        suspend fun requireNoCycle(issue: Issue) {
            if (graph().isOnCycle(issue.id)) {
                throw CircularDependencyException(
                    "That would make a circular dependency: \"${issue.title}\" would end up waiting " +
                        "for itself through its blockers or its parent"
                )
            }
        }

        /** A copy of [issue] under [parentId]; changing project gives it a new number. */
        suspend fun reparent(issue: Issue, parentId: IssueId?): Issue {
            val parent = parentId?.let { get(it) }
            if (parent != null && (parent.id == issue.id || graph().ancestors(parent).any { it.id == issue.id })) {
                throw HierarchyViolationException(issue.type, parent.type, "Cannot move issue to its own descendant")
            }
            validateHierarchy(issue.type, parent?.type)
            val projectId = parent?.projectId ?: issue.projectId
            val moved = Issue.fromSnapshot(
                issue.toSnapshot().copy(
                    parentId = parentId,
                    projectId = projectId,
                    number = issue.number.takeIf { projectId == issue.projectId },
                    updatedAt = timeProvider.now()
                ),
                timeProvider
            )
            put(moved)
            return moved
        }

        /** Refuses to delete what another session holds, and notes on [issue] that it was forced. */
        suspend fun requireNotHeld(issue: Issue, withDescendants: Boolean, force: Boolean, reason: String?) {
            if (force && reason.isNullOrBlank()) throw ValidationException("force needs a reason")
            val graph = graph()
            val below = if (withDescendants) unfinishedBelow(graph.children(issue), graph) else emptyList()
            val held = heldByOthersAmong(listOf(issue) + below)
            if (held.isEmpty()) return
            if (!force) {
                throw StatusChangeRefusedException(
                    "Cannot delete ${name(issue)}: ${holdNotes(issue, below, held, Hold::note).joinToString("; ")}.",
                    wayOut(listOf(issue) + below, held.keys, onlyHeld = true),
                    onlyHeld = true
                )
            }
            val note = "Forced delete (${holdNotes(issue, below, held, Hold::unnamed).joinToString("; ")}): $reason"
            TextLimits.checkReason(reason.orEmpty())
            issue.appendNote(note)
            put(issue)
            save()
        }

        private suspend fun holdNotes(
            issue: Issue,
            below: List<Issue>,
            held: Map<IssueId, Hold>,
            text: (Hold) -> String
        ): List<String> {
            val heldBelow = below.filter { it.id in held }
            return listOfNotNull(held[issue.id]?.let(text)) +
                heldBelow.take(MAX_NAMED).map { "${name(it)}: ${text(held.getValue(it.id))}" } +
                listOfNotNull("others are held too".takeIf { heldBelow.size > MAX_NAMED })
        }

        /** What an agent can do about a refusal. */
        private fun wayOut(concerned: List<Issue>, held: Set<IssueId>, onlyHeld: Boolean): String =
            if (onlyHeld && concerned.filter { it.id in held }.all { it.isStartedOnDashboard }) {
                " If the person you work for started it and wants this, pass force=true with a reason"
            } else {
                " Fix that, or pass force=true with a reason"
            }

        suspend fun heldByOthersAmong(list: List<Issue>): Map<IssueId, Hold> =
            heldByOthers(list, currentCaller(), agentState, timeProvider)

        /**
         * Changes a status with its consequences for claims and children. A task that another
         * live session holds is changed only with force, whatever the new status and whoever
         * asks. [caller] is the session that will hold a task it starts, or null for none.
         */
        suspend fun changeStatus(
            issue: Issue,
            status: IssueStatus,
            force: Boolean,
            reason: String?,
            caller: String?,
            forceHoldOnly: Boolean = false
        ) {
            if (force && reason.isNullOrBlank()) throw ValidationException("force needs a reason")
            val graph = graph()
            val starting = status == IssueStatus.IN_PROGRESS
            if (!starting && !force) requireNotTakenAway(issue, verbFor(status))
            val finishing = status == IssueStatus.DONE
            val openChildren = graph.children(issue).filter { !it.isFinished }
            // Finishing or canceling a parent ends the work under it too.
            val ending = finishing || status == IssueStatus.CANCELED
            val below = if (ending) unfinishedBelow(openChildren, graph) else emptyList()
            val (takeable, held) = heldByOthersAmong(listOf(issue) + below).entries
                .partition { it.value.takeable }
                .let { (own, others) -> own.associate { it.toPair() } to others.associate { it.toPair() } }

            val blocking = if (starting || finishing) blockers(issue, graph) else emptyList()
            val unfinished = openChildren.takeIf { finishing && it.isNotEmpty() }
                ?.let { "subtasks are unfinished: ${names(it)}" }
            suspend fun reasons(hold: (Hold) -> String) =
                blocking + holdNotes(issue, below, held, hold) + listOfNotNull(unfinished)
            val refusals = reasons(Hold::note)
            if (refusals.isNotEmpty()) {
                val verb = verbFor(status)
                val onlyHeld = blocking.isEmpty() && unfinished == null
                if (!force || (forceHoldOnly && !onlyHeld)) {
                    throw StatusChangeRefusedException(
                        "Cannot $verb ${name(issue)}: ${refusals.joinToString("; ")}.",
                        wayOut(listOf(issue) + below, held.keys, onlyHeld),
                        onlyHeld = onlyHeld
                    )
                }
                val note = "Forced $verb (${reasons(Hold::unnamed).joinToString("; ")}): $reason"
                TextLimits.checkReason(reason.orEmpty())
                issue.appendNote(note)
            }

            issue.setStatus(status)
            if (finishing) issue.unblock()
            when {
                starting && caller != null && graph.isLeaf(issue) -> issue.claim(caller)
                !starting || issue.id in held || issue.id in takeable -> issue.releaseClaim()
            }
            put(issue)
            agentState?.forgetTakeover(issue.id, currentCaller())
            takeOver(takeable)

            below.forEach { child ->
                child.setStatus(IssueStatus.CANCELED)
                child.releaseClaim()
                put(child)
            }
        }

        /** What stands in the way of starting or finishing [issue]. */
        private suspend fun blockers(issue: Issue, graph: TaskGraph): List<String> {
            val open = graph.openBlockers(issue)
            return listOfNotNull(
                open.takeIf { it.isNotEmpty() }?.let { "blockers are open: ${names(it)}" },
                issue.blockedReason?.let { "it is marked blocked: $it" },
                graph.heldByAncestor(issue)?.blockedReason?.let { "its parent is marked blocked: $it" }
            )
        }

        private fun verbFor(status: IssueStatus): String = when (status) {
            IssueStatus.DONE -> "complete"
            IssueStatus.IN_PROGRESS -> "start"
            IssueStatus.CANCELED -> "cancel"
            else -> "change"
        }

        private fun unfinishedBelow(children: List<Issue>, graph: TaskGraph): List<Issue> = children +
            children.flatMap { child -> unfinishedBelow(graph.children(child).filter { !it.isFinished }, graph) }

        /**
         * Brings [parentId] and everything above it in step with its children: in progress once
         * one has started, done when the last one finishes, reopened when one is unfinished.
         *
         * @return the parents that changed
         */
        suspend fun rollUp(parentId: IssueId?): List<Issue> {
            if (parentId == null) return emptyList()
            val graph = graph()
            val parent = issues[parentId] ?: return emptyList()
            val changed = mutableListOf<Issue>()
            for (issue in listOf(parent) + graph.ancestors(parent)) {
                val status = rolledUpStatus(issue, graph.children(issue))
                if (status != null && status != issue.status) {
                    issue.setStatus(status)
                    issue.releaseClaim()
                    put(issue)
                    changed.add(issue)
                }
            }
            return changed
        }

        private fun rolledUpStatus(parent: Issue, children: List<Issue>): IssueStatus? {
            if (children.isEmpty()) return null
            val started = children.any { it.status in STARTED }
            val waiting = parent.status == IssueStatus.BACKLOG || parent.status == IssueStatus.TODO
            return when {
                children.all { it.isFinished } -> when {
                    parent.isFinished -> null
                    children.all { it.status == IssueStatus.CANCELED } -> IssueStatus.CANCELED
                    else -> IssueStatus.DONE
                }
                parent.isFinished -> if (started) IssueStatus.IN_PROGRESS else IssueStatus.TODO
                waiting && started -> IssueStatus.IN_PROGRESS
                else -> null
            }
        }
    }

    private companion object {
        const val MAX_NAMED = 10
        val STARTED = setOf(IssueStatus.IN_PROGRESS, IssueStatus.IN_REVIEW, IssueStatus.DONE)
    }
}
