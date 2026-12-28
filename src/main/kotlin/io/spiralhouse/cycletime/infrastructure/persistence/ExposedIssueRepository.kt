package io.spiralhouse.cycletime.infrastructure.persistence

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.IssueSnapshot
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.IssueSort
import io.spiralhouse.cycletime.domain.repositories.Slice
import io.spiralhouse.cycletime.domain.repositories.number
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.*
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueDependenciesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.statements.UpdateBuilder
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.slf4j.LoggerFactory

/**
 * Repository implementation for Issue entities using Exposed ORM.
 *
 * This repository handles the persistence of Issue aggregates, managing the complex
 * mapping between domain entities and database records. It implements the Snapshot
 * pattern for entity reconstitution and handles the intricate dependency relationships
 * between issues.
 *
 * ## Design Decisions
 *
 * ### Dependency Management
 * The repository uses a normalized approach for storing issue dependencies in a separate
 * table (IssueDependenciesTable). Each dependency relationship is stored as a separate
 * row with a type indicator ("depends" or "blocks"). This design allows for:
 * - Efficient querying of dependencies and blockers
 * - Proper foreign key constraints and referential integrity
 * - Clear separation between different types of relationships
 *
 * ### Batch Operations
 * The `saveAll` method processes issues sequentially within a single transaction to
 * maintain consistency. While this approach ensures data integrity, future optimizations
 * could include batch inserts for improved performance with large datasets.
 *
 * ### Snapshot Pattern
 * The repository uses the Snapshot pattern to maintain a clear separation between
 * domain logic and persistence concerns. This allows the domain entities to remain
 * persistence-agnostic while still supporting complex reconstitution logic.
 *
 * @property timeProvider The time provider for entity reconstitution, defaults to SystemTimeProvider
 */
@ThreadSafe // Documenting thread-safety guarantee
class ExposedIssueRepository(
    timeProvider: TimeProvider = SystemTimeProvider(),
    database: Database
) : BaseExposedRepository(timeProvider, database), IssueRepository {

    companion object {
        private val logger = LoggerFactory.getLogger(ExposedIssueRepository::class.java)
        private const val BLOCKS = "blocks"
        private const val MAX_IN_LIST = 200

        /** The same order as TaskGraph.projectOrder. */
        private val PROJECT_ORDER = listOf(
            IssuesTable.position to SortOrder.ASC_NULLS_LAST,
            IssuesTable.number to SortOrder.ASC_NULLS_LAST,
            IssuesTable.createdAt to SortOrder.ASC,
            IssuesTable.id to SortOrder.ASC
        )
    }

    /**
     * Finds an issue by its unique identifier.
     *
     * Retrieves a complete Issue aggregate including all its dependency relationships.
     * The method performs a single query to fetch the issue data and then loads its
     * dependencies from the IssueDependenciesTable.
     *
     * Excludes soft-deleted issues (where deleted_at IS NOT NULL).
     *
     * @param id The issue ID to search for
     * @return The fully reconstituted Issue entity if found and not deleted, null otherwise
     */
    override suspend fun findById(id: IssueId): Issue? = dbQuery {
        IssuesTable
            .selectAll()
            .where {
                (IssuesTable.id eq id.value) and
                (IssuesTable.deletedAt.isNull())
            }
            .toIssues()
            .singleOrNull()
    }

    /**
     * Finds all issues belonging to a specific project.
     *
     * @param projectId The project ID to search for
     * @return List of issues in the project, ordered by creation date
     */
    override suspend fun findByProject(projectId: ProjectId): List<Issue> = dbQuery {
        findIssuesByCondition { IssuesTable.projectId eq projectId.value }
    }

    /**
     * Finds all issues that are children of a specific parent issue.
     *
     * Useful for building issue hierarchies and understanding task breakdown structures.
     *
     * @param parentId The parent issue ID to search for
     * @return List of child issues
     */
    override suspend fun findByParent(parentId: IssueId): List<Issue> = dbQuery {
        findIssuesByCondition { IssuesTable.parentId eq parentId.value }
    }

    /**
     * Finds all issues assigned to a specific user.
     *
     * @param assigneeId The assignee ID to search for
     * @return List of issues assigned to the user
     */
    override suspend fun findByAssignee(assigneeId: String): List<Issue> = dbQuery {
        findIssuesByCondition { IssuesTable.assigneeId eq assigneeId }
    }

    /**
     * Finds all issues with a specific status.
     *
     * @param status The issue status to search for
     * @return List of issues with the matching status
     */
    override suspend fun findByStatus(status: IssueStatus): List<Issue> = dbQuery {
        findIssuesByCondition { IssuesTable.status eq status.name }
    }

    /**
     * Finds all issues of a specific type.
     *
     * @param type The issue type to search for
     * @return List of issues of the specified type
     */
    override suspend fun findByType(type: IssueType): List<Issue> = dbQuery {
        findIssuesByCondition { IssuesTable.type eq type.name }
    }

    /**
     * Persists an issue to the repository.
     *
     * This method implements an upsert pattern - it updates existing issues or
     * inserts new ones based on ID existence. Dependencies are always refreshed
     * to ensure consistency with the current domain state.
     *
     * Transaction behavior:
     * - All operations occur within a single transaction
     * - If any operation fails, all changes are rolled back
     * - Dependencies are updated after the main record to ensure FK integrity
     *
     * @param issue The issue to save
     * @throws Exception if database operation fails
     */
    override suspend fun save(issue: Issue) {
        dbQuery {
            val exists = checkIssueExists(issue.id)

            if (exists) {
                updateIssue(issue)
            } else {
                insertIssue(issue)
            }

            // Always refresh dependencies to match current domain state
            updateIssueDependencies(issue)
        }
    }

    /**
     * Persists multiple issues to the repository in a single transaction.
     *
     * This method is optimized for batch operations and ensures all issues are saved
     * atomically. If any issue fails to save, the entire batch is rolled back.
     *
     * Performance optimizations:
     * - Single transaction for all operations (atomic commit)
     * - Batch existence check to minimize database queries
     * - Grouped processing of updates vs inserts
     * - Deferred dependency updates for better cache utilization
     *
     * @param issues The list of issues to save
     * @throws Exception if any database operation fails, rolling back all changes
     */
    override suspend fun saveAll(issues: List<Issue>) {
        if (issues.isEmpty()) return

        dbQuery {
            // Batch check existence to minimize queries
            val existenceMap = issues.associate { issue ->
                issue.id to checkIssueExists(issue.id)
            }

            // Group by operation type
            val existingIssues = issues.filter { existenceMap[it.id] == true }
            val newIssues = issues.filter { existenceMap[it.id] == false }

            // Batch process updates
            existingIssues.forEach { issue ->
                updateIssue(issue)
            }

            // Batch process inserts
            newIssues.forEach { issue ->
                insertIssue(issue)
            }

            // Update all dependencies after main records are saved
            // This improves cache locality and reduces FK check overhead
            issues.forEach { issue ->
                updateIssueDependencies(issue)
            }
        }
    }

    /**
     * Deletes an issue from the repository.
     *
     * This method ensures proper cleanup of all related data:
     * 1. Removes all dependency relationships (both as blocker and blocked)
     * 2. Deletes the issue record itself
     *
     * Note: Child issues are not automatically deleted. The application layer
     * should handle cascading deletes if required.
     *
     * @param id The ID of the issue to delete
     */
    override suspend fun delete(id: IssueId) {
        dbQuery {
            // Delete all dependency relationships first to maintain referential integrity
            deleteIssueDependencies(id)
            // Then delete the issue itself
            IssuesTable.deleteWhere { IssuesTable.id eq id.value }
        }
    }

    /**
     * Checks if an issue exists in the repository.
     *
     * @param id The issue ID to check
     * @return true if the issue exists, false otherwise
     */
    override suspend fun exists(id: IssueId): Boolean = dbQuery {
        checkIssueExists(id)
    }

    /**
     * Soft-deletes an issue by setting deleted_at timestamp.
     *
     * Cascades the deletion to all descendant issues using iterative tree traversal.
     * All operations occur in a single transaction for atomicity.
     *
     * @param id The issue ID to soft-delete
     * @throws IssueNotFoundException if issue does not exist
     */
    override suspend fun softDelete(id: IssueId) {
        dbQuery {
            // 1. Verify issue exists
            val exists = IssuesTable
                .selectAll()
                .where { IssuesTable.id eq id.value }
                .count() > 0

            if (!exists) {
                throw io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException(id.value)
            }

            // 2. Collect all descendants using iterative traversal
            val allDescendants = collectAllDescendants(id.value)

            // 3. Batch update all (root + descendants) with deleted_at timestamp
            val now = timeProvider.now()
            val idsToDelete = listOf(id.value) + allDescendants

            val updateCount = IssuesTable.update({
                (IssuesTable.id inList idsToDelete) and IssuesTable.deletedAt.isNull()
            }) {
                it[deletedAt] = now
            }

            logger.info("Soft-deleted issue ${id.value} with ${allDescendants.size} descendants ($updateCount total records)")
        }
    }

    /**
     * Restores a soft-deleted issue by clearing deleted_at timestamp.
     *
     * Validates that the parent issue (if any) is not deleted before allowing restoration.
     * Does NOT cascade to child issues - they must be restored explicitly.
     *
     * @param id The issue ID to restore
     * @throws IssueNotFoundException if issue does not exist
     * @throws ParentIssueDeletedException if parent issue is still deleted
     */
    override suspend fun restore(id: IssueId) {
        dbQuery {
            // 1. Find issue (including deleted)
            val issueRow = IssuesTable
                .selectAll()
                .where { IssuesTable.id eq id.value }
                .singleOrNull()
                ?: throw io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException(id.value)

            // 2. Get parent_id and check if parent is deleted
            val parentIdValue = issueRow[IssuesTable.parentId]
            if (parentIdValue != null) {
                // Check if parent exists and is NOT deleted
                val parentActive = IssuesTable
                    .selectAll()
                    .where {
                        (IssuesTable.id eq parentIdValue) and
                        (IssuesTable.deletedAt.isNull())
                    }
                    .count() > 0

                if (!parentActive) {
                    throw io.spiralhouse.cycletime.domain.exceptions.ParentIssueDeletedException(
                        "Cannot restore issue ${id.value}: parent $parentIdValue is deleted"
                    )
                }
            }

            // 3. Restore (does NOT cascade to children)
            val updateCount = IssuesTable.update({
                IssuesTable.id eq id.value
            }) {
                it[deletedAt] = null
            }

            if (updateCount > 0) {
                logger.info("Restored issue ${id.value} (children not auto-restored)")
            }
        }
    }

    /**
     * Finds all soft-deleted issues.
     *
     * @return List of deleted issues (where deleted_at IS NOT NULL)
     */
    override suspend fun findDeleted(): List<Issue> = dbQuery {
        IssuesTable
            .selectAll()
            .where { IssuesTable.deletedAt.isNotNull() }
            .orderBy(IssuesTable.deletedAt to SortOrder.DESC)
            .toIssues()
    }

    /**
     * Finds an issue by ID, including soft-deleted issues.
     *
     * @param id The issue ID to find
     * @return The issue if found (including deleted), null otherwise
     */
    override suspend fun findIncludingDeleted(id: IssueId): Issue? = dbQuery {
        IssuesTable
            .selectAll()
            .where { IssuesTable.id eq id.value }
            .toIssues()
            .singleOrNull()
    }

    override suspend fun findAll(): List<Issue> = dbQuery {
        IssuesTable.selectAll().where { IssuesTable.deletedAt.isNull() }.toIssues()
    }

    override suspend fun findByIds(ids: Collection<IssueId>): List<Issue> = dbQuery {
        ids.map { it.value }.distinct().chunked(MAX_IN_LIST).flatMap { some ->
            outlines()
                .where { (IssuesTable.id inList some) and IssuesTable.deletedAt.isNull() }
                .toIssues(omitted = true)
        }
    }

    override suspend fun findOutlines(): List<Issue> = dbQuery {
        outlines().where { IssuesTable.deletedAt.isNull() }.toIssues(omitted = true)
    }

    override suspend fun findDeletedOutlines(): List<Issue> = dbQuery {
        outlines()
            .where { IssuesTable.deletedAt.isNotNull() }
            .orderBy(IssuesTable.deletedAt to SortOrder.DESC)
            .toIssues(omitted = true)
    }

    override suspend fun descriptionsContaining(projectId: ProjectId?, text: String): Set<IssueId> = dbQuery {
        val matching = IssuesTable.select(IssuesTable.id)
            .where { IssuesTable.description.lowerCase() like containing(text.lowercase()) }
        projectId?.let { matching.andWhere { IssuesTable.projectId eq it.value } }
        matching.mapTo(HashSet()) { IssueId.fromString(it[IssuesTable.id].value) }
    }

    override suspend fun issueCounts(projectIds: Collection<ProjectId>): Map<ProjectId, Int> = dbQuery {
        val number = IssuesTable.id.count()
        val counts = IssuesTable.select(IssuesTable.projectId, number)
            .where { (IssuesTable.projectId inList projectIds.map { it.value }) and IssuesTable.deletedAt.isNull() }
            .groupBy(IssuesTable.projectId)
            .associate { it[IssuesTable.projectId] to it[number].toInt() }
        projectIds.associateWith { counts[it.value] ?: 0 }
    }

    /** Every column but the description, which is most of what a backlog weighs. */
    private fun outlines(): Query = IssuesTable.select(IssuesTable.columns - IssuesTable.description)

    override suspend fun page(query: IssueQuery): Slice<Issue> = dbQuery {
        val matching = outlines().where { IssuesTable.deletedAt.isNull() }
        query.projectId?.let { matching.andWhere { IssuesTable.projectId eq it.value } }
        query.parentId?.let { matching.andWhere { IssuesTable.parentId eq it.value } }
        query.among?.let { among -> matching.andWhere { IssuesTable.projectId inList among.map { it.value } } }
        // Early versions stored lower-case names.
        query.status?.let { matching.andWhere { IssuesTable.status.lowerCase() eq it.name.lowercase() } }
        query.type?.let { matching.andWhere { IssuesTable.type.lowerCase() eq it.name.lowercase() } }
        query.priority?.let { matching.andWhere { IssuesTable.priority eq it.level } }
        query.label?.let { label ->
            matching.andWhere {
                exists(
                    IssueLabelsTable.selectAll().where {
                        (IssueLabelsTable.issueId eq IssuesTable.id) and
                            (IssueLabelsTable.label.lowerCase() eq label.lowercase())
                    }
                )
            }
        }
        query.text?.let { text ->
            val pattern = containing(text.lowercase())
            matching.andWhere {
                val words = (IssuesTable.title.lowerCase() like pattern) or
                    (IssuesTable.description.lowerCase() like pattern)
                query.number?.let { words or (IssuesTable.number eq it) } ?: words
            }
        }
        val total = matching.count().toInt()
        val first = when (query.sort) {
            IssueSort.ORDER -> emptyList()
            IssueSort.PRIORITY -> listOf(IssuesTable.priority to SortOrder.DESC)
            IssueSort.UPDATED -> listOf(IssuesTable.updatedAt to SortOrder.DESC)
        }
        val byProject = listOfNotNull((IssuesTable.projectId to SortOrder.ASC).takeIf { query.projectId == null })
        val order = byProject + first + PROJECT_ORDER
        val items = matching.orderBy(*order.toTypedArray())
            .limit(query.limit).offset(query.offset.toLong())
            .toIssues(omitted = true)
        Slice(items, total)
    }

    override suspend fun taskCounts(projectIds: Collection<ProjectId>): Map<ProjectId, Map<IssueStatus, Int>> =
        dbQuery {
            val child = IssuesTable.alias("child")
            val number = IssuesTable.id.count()
            val rows = IssuesTable.select(IssuesTable.projectId, IssuesTable.status, number)
                .where {
                    (IssuesTable.projectId inList projectIds.map { it.value }) and
                        IssuesTable.deletedAt.isNull() and
                        notExists(
                            child.selectAll().where {
                                (child[IssuesTable.parentId] eq IssuesTable.id) and
                                    child[IssuesTable.deletedAt].isNull()
                            }
                        )
                }
                .groupBy(IssuesTable.projectId, IssuesTable.status)
                .toList()
            projectIds.associateWith { id ->
                rows.filter { it[IssuesTable.projectId] == id.value }
                    .groupingBy { IssueStatus.fromString(it[IssuesTable.status]) }
                    .fold(0) { sum, row -> sum + row[number].toInt() }
            }
        }

    override suspend fun labels(projectId: ProjectId): List<String> = dbQuery {
        IssueLabelsTable.innerJoin(IssuesTable, { issueId }, { id })
            .select(IssueLabelsTable.label)
            .where { (IssuesTable.projectId eq projectId.value) and IssuesTable.deletedAt.isNull() }
            .withDistinct()
            .map { it[IssueLabelsTable.label] }
            .sortedBy { it.lowercase() }
    }

    override suspend fun findByNumber(projectId: ProjectId, number: Int): Issue? = dbQuery {
        IssuesTable
            .selectAll()
            .where { (IssuesTable.projectId eq projectId.value) and (IssuesTable.number eq number) }
            .toIssues()
            .singleOrNull()
    }

    /**
     * Collects all descendant issue IDs using iterative tree traversal.
     *
     * Uses breadth-first search to avoid stack overflow with deep hierarchies.
     * All operations occur within the same transaction.
     *
     * @param parentId The parent issue ID to start from
     * @return List of all descendant issue IDs (children, grandchildren, etc.)
     */
    private fun collectAllDescendants(parentId: String): List<String> {
        val descendants = mutableListOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(parentId)

        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()

            // Find all children of current issue
            val children = IssuesTable
                .select(IssuesTable.id)
                .where { IssuesTable.parentId eq currentId }
                .map { it[IssuesTable.id].value }

            descendants.addAll(children)
            children.forEach { queue.add(it) }
        }

        return descendants
    }

    /**
     * Updates an existing row. projectId and parentId must be written too, or moving an issue
     * would silently orphan it (SPI-690).
     */
    private fun updateIssue(issue: Issue) {
        numberIfNeeded(issue)
        IssuesTable.update({ IssuesTable.id eq issue.id.value }) {
            writeColumns(it, issue)
        }
    }

    private fun insertIssue(issue: Issue) {
        numberIfNeeded(issue)
        IssuesTable.insert {
            it[id] = EntityID(issue.id.value, IssuesTable)
            it[createdAt] = issue.createdAt
            writeColumns(it, issue)
        }
    }

    private fun writeColumns(it: UpdateBuilder<*>, issue: Issue) {
        it[IssuesTable.projectId] = issue.projectId?.value
        it[IssuesTable.parentId] = issue.parentId?.value
        it[IssuesTable.title] = issue.title
        if (!issue.descriptionOmitted) it[IssuesTable.description] = issue.description
        it[IssuesTable.type] = issue.type.name
        it[IssuesTable.status] = issue.status.name
        it[IssuesTable.priority] = issue.priority.level
        it[IssuesTable.estimate] = if (issue.estimate.hasValue()) issue.estimate.value else null
        it[IssuesTable.assigneeId] = issue.assigneeId
        it[IssuesTable.number] = issue.number
        it[IssuesTable.position] = issue.position
        it[IssuesTable.blockedReason] = issue.blockedReason
        it[IssuesTable.claimedBy] = issue.claimedBy
        it[IssuesTable.claimedAt] = issue.claimedAt
        it[IssuesTable.updatedAt] = issue.updatedAt
    }

    /**
     * Takes the next number from the project's counter. The update locks the project row until
     * the transaction ends, so two writers cannot get the same number, and a number is never
     * handed out twice.
     */
    private fun numberIfNeeded(issue: Issue) {
        val project = issue.projectId?.value ?: return
        if (issue.number != null) return
        ProjectsTable.update({ ProjectsTable.id eq project }) {
            with(SqlExpressionBuilder) { it.update(nextIssueNumber, nextIssueNumber + 1) }
        }
        val next = ProjectsTable
            .select(ProjectsTable.nextIssueNumber)
            .where { ProjectsTable.id eq project }
            .singleOrNull()
            ?.get(ProjectsTable.nextIssueNumber)
            ?: return
        issue.assignNumber(next - 1)
    }

    /**
     * Replaces the blocker and label rows owned by an issue. A row in the dependencies table
     * means "blocked_id is blocked by blocker_id"; rows that older versions wrote with another
     * type mean the same.
     */
    private fun updateIssueDependencies(issue: Issue) {
        deleteIssueDependencies(issue.id)
        issue.blockedBy.forEach { blocker ->
            IssueDependenciesTable.insert {
                it[id] = "${blocker.value}_${issue.id.value}"
                it[blockerId] = blocker.value
                it[blockedId] = issue.id.value
                it[dependencyType] = BLOCKS
                it[createdAt] = issue.updatedAt
            }
        }
        IssueLabelsTable.deleteWhere { IssueLabelsTable.issueId eq issue.id.value }
        issue.labels.forEach { value ->
            IssueLabelsTable.insert {
                it[issueId] = issue.id.value
                it[label] = value
            }
        }
    }

    /**
     * Removes the rows in which this issue is the blocked one. Rows where it blocks others
     * belong to those issues and are left alone.
     */
    private fun deleteIssueDependencies(issueId: IssueId) {
        IssueDependenciesTable.deleteWhere {
            IssueDependenciesTable.blockedId eq issueId.value
        }
    }

    /** Reconstitutes the selected issues, loading blockers and labels in one query each. */
    private fun Query.toIssues(omitted: Boolean = false): List<Issue> {
        val rows = toList()
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it[IssuesTable.id].value }
        // Above this size, reading the whole table is cheaper than a huge IN list.
        val narrow = ids.size <= MAX_IN_LIST

        val blockers = IssueDependenciesTable
            .select(IssueDependenciesTable.blockedId, IssueDependenciesTable.blockerId)
            .apply { if (narrow) where { IssueDependenciesTable.blockedId inList ids } }
            .groupBy(
                { it[IssueDependenciesTable.blockedId] },
                { IssueId.fromString(it[IssueDependenciesTable.blockerId]) }
            )
        val labels = IssueLabelsTable
            .select(IssueLabelsTable.issueId, IssueLabelsTable.label)
            .apply { if (narrow) where { IssueLabelsTable.issueId inList ids } }
            .groupBy({ it[IssueLabelsTable.issueId] }, { it[IssueLabelsTable.label] })

        return rows.map { row ->
            val id = row[IssuesTable.id].value
            row.toIssue(blockers[id].orEmpty(), labels[id].orEmpty(), omitted)
        }
    }

    private fun ResultRow.toIssue(blockers: List<IssueId>, labels: List<String>, omitted: Boolean): Issue {
        val snapshot = IssueSnapshot(
            id = IssueId.fromString(this[IssuesTable.id].value),
            title = this[IssuesTable.title],
            description = if (omitted) null else this[IssuesTable.description],
            descriptionOmitted = omitted,
            type = IssueType.fromString(this[IssuesTable.type]),
            status = IssueStatus.fromString(this[IssuesTable.status]),
            parentId = this[IssuesTable.parentId]?.let { IssueId.fromString(it) },
            // Empty strings were written by early versions for "no project".
            projectId = this[IssuesTable.projectId]?.takeIf { it.isNotBlank() }?.let { ProjectId.fromString(it) },
            estimate = this[IssuesTable.estimate]?.let { Estimate.of(it) } ?: Estimate.none(),
            assigneeId = this[IssuesTable.assigneeId],
            blockedBy = blockers,
            createdAt = this[IssuesTable.createdAt],
            updatedAt = this[IssuesTable.updatedAt],
            deletedAt = this[IssuesTable.deletedAt],
            priority = Priority.fromLevel(this[IssuesTable.priority]),
            number = this[IssuesTable.number],
            position = this[IssuesTable.position],
            labels = labels,
            blockedReason = this[IssuesTable.blockedReason],
            claimedBy = this[IssuesTable.claimedBy],
            claimedAt = this[IssuesTable.claimedAt]
        )

        return Issue.fromSnapshot(snapshot, timeProvider)
    }

    /**
     * Checks if an issue exists in the database and is not soft-deleted.
     *
     * Uses SELECT 1 with LIMIT 1 for optimal performance, as we only need
     * to know existence, not retrieve the actual data.
     *
     * @param id The issue ID to check
     * @return true if the issue exists and is not deleted, false otherwise
     */
    private fun checkIssueExists(id: IssueId): Boolean {
        return IssuesTable
            .selectAll()
            .where {
                (IssuesTable.id eq id.value) and
                (IssuesTable.deletedAt.isNull())
            }
            .limit(1)
            .count() > 0
    }

    // ================== Helper Methods ==================

    /**
     * Finds issues matching a specific condition.
     *
     * This is a reusable helper method that reduces code duplication across
     * the various find methods. Automatically filters out soft-deleted issues.
     *
     * @param condition The SQL condition to apply
     * @return List of issues matching the condition (excluding deleted)
     */
    private fun findIssuesByCondition(condition: SqlExpressionBuilder.() -> Op<Boolean>): List<Issue> {
        return IssuesTable
            .selectAll()
            .where {
                condition() and IssuesTable.deletedAt.isNull()
            }
            .orderBy(IssuesTable.createdAt to SortOrder.ASC, IssuesTable.number to SortOrder.ASC)
            .toIssues()
    }

    /**
     * Finds all soft-deleted issues that were deleted before the specified cutoff date.
     * Used by the data retention service to identify issues eligible for permanent deletion.
     *
     * @param cutoffDate Only issues deleted before this timestamp are returned
     * @return List of issues eligible for permanent deletion
     */
    override suspend fun findDeletedBefore(cutoffDate: kotlinx.datetime.Instant): List<Issue> = dbQuery {
        IssuesTable
            .selectAll()
            .where {
                IssuesTable.deletedAt.isNotNull() and
                (IssuesTable.deletedAt less cutoffDate)
            }
            .toIssues()
    }

    /**
     * Permanently deletes an issue from the database (hard delete).
     *
     * This operation is IRREVERSIBLE. Uses SQL DELETE, not UPDATE.
     * Caller must ensure child entities are purged first.
     *
     * @param id The issue ID to permanently delete
     */
    override suspend fun purge(id: IssueId) {
        dbQuery {
            // Delete dependencies first (both where this issue blocks others and is blocked by others)
            IssueDependenciesTable.deleteWhere {
                (IssueDependenciesTable.blockerId eq id.value) or
                (IssueDependenciesTable.blockedId eq id.value)
            }

            IssueLabelsTable.deleteWhere { IssueLabelsTable.issueId eq id.value }
            IssuesTable.update({ IssuesTable.parentId eq id.value }) { it[parentId] = null }

            // Then hard delete the issue itself
            IssuesTable.deleteWhere { IssuesTable.id eq id.value }
        }
    }

    /**
     * Permanently deletes all soft-deleted issues that were deleted before the cutoff date.
     *
     * Implements cascade logic: deletes all child issues (subtasks) FIRST, then parent issues.
     * This maintains referential integrity and prevents orphaned records.
     *
     * @param cutoffDate Only issues deleted before this timestamp are purged
     * @return Number of issues permanently deleted
     */
    override suspend fun purgeDeletedBefore(cutoffDate: kotlinx.datetime.Instant): Int {
        return dbQuery {
            val issues = findDeletedBefore(cutoffDate)

            // Sort by hierarchy depth descending: deepest children first (Subtask depth=2, Story depth=1, Epic depth=0)
            val sortedIssues = sortByHierarchyDepthDescending(issues)

            sortedIssues.forEach { issue ->
                purgeIssueAndRelations(issue)
            }

            logger.info("Purged ${sortedIssues.size} issues deleted before $cutoffDate")
            sortedIssues.size
        }
    }

    /**
     * Permanently deletes an issue and all its related data (dependencies, labels).
     *
     * This is a low-level operation that does NOT check hierarchy constraints.
     * Caller must ensure children are deleted before parents.
     *
     * @param issue The issue to permanently delete
     */
    private fun purgeIssueAndRelations(issue: Issue) {
        // Delete dependencies (both where this issue blocks others and is blocked by others)
        IssueDependenciesTable.deleteWhere {
            (IssueDependenciesTable.blockerId eq issue.id.value) or
            (IssueDependenciesTable.blockedId eq issue.id.value)
        }

        // Delete labels associated with this issue
        IssueLabelsTable.deleteWhere { IssueLabelsTable.issueId eq issue.id.value }

        // A child that outlives this purge is detached
        IssuesTable.update({ IssuesTable.parentId eq issue.id.value }) { it[parentId] = null }

        // Delete the issue itself
        IssuesTable.deleteWhere { IssuesTable.id eq issue.id.value }
    }

    /**
     * Sorts issues by hierarchy depth in descending order (deepest children first).
     *
     * This ensures children are processed before parents, maintaining referential integrity
     * during cascade delete operations.
     *
     * @param issues List of issues to sort
     * @return Issues sorted by depth descending (deepest first)
     */
    private fun sortByHierarchyDepthDescending(issues: List<Issue>): List<Issue> {
        val issueMap = issues.associateBy { it.id }

        fun calculateDepth(issue: Issue): Int {
            return if (issue.parentId == null) 0
            else {
                val parent = issueMap[issue.parentId]
                if (parent != null) 1 + calculateDepth(parent)
                else 0 // Parent not in deletion set, treat as root
            }
        }

        return issues.sortedByDescending { calculateDepth(it) }
    }
}
