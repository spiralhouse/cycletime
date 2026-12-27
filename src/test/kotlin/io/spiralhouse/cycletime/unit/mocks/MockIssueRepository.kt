package io.spiralhouse.cycletime.unit.mocks

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.*
import org.jetbrains.exposed.sql.Database

/**
 * Mock implementation of IssueRepository for unit testing.
 *
 * This mock provides a controlled environment for testing Application Services
 * without dependencies on the database or Exposed ORM. It maintains test data
 * in memory and allows for precise control over return values and behavior.
 *
 * ## Design Features:
 * - **Constructor Compatibility**: Matches ExposedIssueRepository constructor
 * - **In-Memory Storage**: Uses mutable collections for test data
 * - **Hierarchical Support**: Maintains parent-child relationships
 * - **Configurable Behavior**: Methods can be overridden to return specific values
 * - **Reset Capability**: Clear all test data between tests
 * - **Thread Safety**: Not thread-safe by design - each test gets its own instance
 *
 * ## Usage Pattern:
 * ```kotlin
 * beforeEach {
 *     mockIssueRepository = MockIssueRepository()
 *     // Pre-populate with test data as needed
 *     mockIssueRepository.issues[issueId] = testIssue
 * }
 * ```
 *
 * @property timeProvider The time provider for entity reconstitution (unused in mock)
 * @property database The database reference (unused in mock)
 */
class MockIssueRepository(
    private val timeProvider: TimeProvider? = null,
    private val database: Database? = null
) : IssueRepository {
    
    // ================================================================================
    // Test Data Storage
    // ================================================================================
    
    /**
     * In-memory storage for issues keyed by IssueId.
     * Direct access allows tests to pre-populate or inspect state.
     */
    val issues: MutableMap<IssueId, Issue> = mutableMapOf()
    
    /**
     * Storage for issues by project ID for efficient project-based queries.
     * Automatically maintained by save() operations.
     */
    val issuesByProject: MutableMap<ProjectId, MutableList<Issue>> = mutableMapOf()
    
    /**
     * Storage for child issues by parent ID for hierarchy queries.
     * Automatically maintained by save() operations.
     */
    val issuesByParent: MutableMap<IssueId, MutableList<Issue>> = mutableMapOf()
    
    /**
     * Storage for issues by assignee for assignee-based queries.
     * Automatically maintained by save() operations.
     */
    val issuesByAssignee: MutableMap<String, MutableList<Issue>> = mutableMapOf()

    /**
     * Storage for deleted issues (soft-deleted) for testing restore operations.
     */
    val deletedIssues: MutableMap<IssueId, Issue> = mutableMapOf()

    /**
     * Counter for tracking method calls during testing.
     */
    var saveCallCount: Int = 0
    var deleteCallCount: Int = 0
    var findCallCount: Int = 0
    var softDeleteCallCount: Int = 0
    var restoreCallCount: Int = 0
    var purgeCallCount: Int = 0
    
    // ================================================================================
    // Repository Interface Implementation
    // ================================================================================
    
    override suspend fun findById(id: IssueId): Issue? {
        findCallCount++
        return issues[id]
    }
    
    override suspend fun findByProject(projectId: ProjectId): List<Issue> {
        findCallCount++
        return issuesByProject[projectId]?.toList() ?: emptyList()
    }
    
    override suspend fun findByParent(parentId: IssueId): List<Issue> {
        findCallCount++
        return issuesByParent[parentId]?.toList() ?: emptyList()
    }
    
    override suspend fun findByAssignee(assigneeId: String): List<Issue> {
        findCallCount++
        return issuesByAssignee[assigneeId]?.toList() ?: emptyList()
    }
    
    override suspend fun findByStatus(status: IssueStatus): List<Issue> {
        findCallCount++
        return issues.values.filter { it.status == status }
    }
    
    override suspend fun findByType(type: IssueType): List<Issue> {
        findCallCount++
        return issues.values.filter { it.type == type }
    }
    
    override suspend fun claim(issue: Issue): Boolean {
        val stored = issues[issue.id] ?: return false
        // The caller's entity is often the stored one, already moved to IN_PROGRESS
        if (stored !== issue && stored.status != IssueStatus.BACKLOG && stored.status != IssueStatus.TODO) {
            return false
        }
        save(issue)
        return true
    }

    override suspend fun save(issue: Issue) {
        saveCallCount++
        issues[issue.id] = issue
        
        // Update project index
        issue.projectId?.let { projectId ->
            issuesByProject.getOrPut(projectId) { mutableListOf() }.apply {
                // Remove existing entry for this issue (for updates)
                removeAll { it.id == issue.id }
                // Add the updated issue
                add(issue)
            }
        }
        
        // Update parent index
        issue.parentId?.let { parentId ->
            issuesByParent.getOrPut(parentId) { mutableListOf() }.apply {
                // Remove existing entry for this issue (for updates)
                removeAll { it.id == issue.id }
                // Add the updated issue
                add(issue)
            }
        }
        
        // Update assignee index
        issue.assigneeId?.let { assigneeId ->
            issuesByAssignee.getOrPut(assigneeId) { mutableListOf() }.apply {
                // Remove existing entry for this issue (for updates)
                removeAll { it.id == issue.id }
                // Add the updated issue
                add(issue)
            }
        }
    }
    
    override suspend fun saveAll(issues: List<Issue>) {
        saveCallCount++
        issues.forEach { issue ->
            save(issue)
        }
    }
    
    override suspend fun delete(id: IssueId) {
        deleteCallCount++
        val issue = issues.remove(id)
        
        // Remove from all indexes
        issue?.let { removedIssue ->
            removedIssue.projectId?.let { projectId ->
                issuesByProject[projectId]?.removeAll { it.id == id }
            }
            
            removedIssue.parentId?.let { parentId ->
                issuesByParent[parentId]?.removeAll { it.id == id }
            }
            
            removedIssue.assigneeId?.let { assigneeId ->
                issuesByAssignee[assigneeId]?.removeAll { it.id == id }
            }
        }
    }
    
    override suspend fun exists(id: IssueId): Boolean {
        return issues.containsKey(id)
    }

    override suspend fun softDelete(id: IssueId) {
        softDeleteCallCount++
        // Mock implementation: move to deletedIssues
        val issue = issues.remove(id)
        issue?.let {
            deletedIssues[id] = it
            // Remove from all indexes
            it.projectId?.let { projectId ->
                issuesByProject[projectId]?.removeAll { i -> i.id == id }
            }
            it.parentId?.let { parentId ->
                issuesByParent[parentId]?.removeAll { i -> i.id == id }
            }
            it.assigneeId?.let { assigneeId ->
                issuesByAssignee[assigneeId]?.removeAll { i -> i.id == id }
            }
        }
    }

    override suspend fun restore(id: IssueId) {
        restoreCallCount++
        // Mock implementation: move from deletedIssues back to issues
        val issue = deletedIssues.remove(id)
        issue?.let {
            issues[id] = it
            // Add back to indexes
            it.projectId?.let { projectId ->
                issuesByProject.getOrPut(projectId) { mutableListOf() }.add(it)
            }
            it.parentId?.let { parentId ->
                issuesByParent.getOrPut(parentId) { mutableListOf() }.add(it)
            }
            it.assigneeId?.let { assigneeId ->
                issuesByAssignee.getOrPut(assigneeId) { mutableListOf() }.add(it)
            }
        }
    }

    override suspend fun findDeleted(): List<Issue> {
        findCallCount++
        return deletedIssues.values.toList()
    }

    override suspend fun findIncludingDeleted(id: IssueId): Issue? {
        findCallCount++
        // Return from either active or deleted issues
        return issues[id] ?: deletedIssues[id]
    }

    override suspend fun findDeletedBefore(cutoffDate: kotlinx.datetime.Instant): List<Issue> {
        findCallCount++
        findException?.let { throw it }
        // Filter by deletedAt < cutoffDate to match real repository behavior
        return deletedIssues.values
            .filter { issue ->
                issue.deletedAt != null && issue.deletedAt!! < cutoffDate
            }
            .toList()
    }

    override suspend fun purge(id: IssueId) {
        purgeCallCount++
        // Hard delete: remove from both active and deleted maps
        issues.remove(id)
        deletedIssues.remove(id)
    }

    override suspend fun purgeDeletedBefore(cutoffDate: kotlinx.datetime.Instant): Int {
        purgeCallCount++
        // Get list of deleted issues to purge (calls findDeletedBefore for exception propagation)
        val toPurge = findDeletedBefore(cutoffDate)

        // Remove them from the deleted map
        toPurge.forEach { issue ->
            deletedIssues.remove(issue.id)
        }

        return toPurge.size
    }

    // ================================================================================
    // Test Utilities
    // ================================================================================
    
    /**
     * Resets all test data and counters to initial state.
     * Call this in beforeEach to ensure test isolation.
     */
    fun reset() {
        issues.clear()
        issuesByProject.clear()
        issuesByParent.clear()
        issuesByAssignee.clear()
        deletedIssues.clear()
        saveCallCount = 0
        deleteCallCount = 0
        findCallCount = 0
        softDeleteCallCount = 0
        restoreCallCount = 0
        purgeCallCount = 0
    }
    
    /**
     * Pre-populates the repository with test issues.
     * Convenience method for test setup.
     */
    fun addTestIssues(vararg issues: Issue) {
        issues.forEach { issue ->
            this.issues[issue.id] = issue
            
            issue.projectId?.let { projectId ->
                issuesByProject.getOrPut(projectId) { mutableListOf() }.add(issue)
            }
            
            issue.parentId?.let { parentId ->
                issuesByParent.getOrPut(parentId) { mutableListOf() }.add(issue)
            }
            
            issue.assigneeId?.let { assigneeId ->
                issuesByAssignee.getOrPut(assigneeId) { mutableListOf() }.add(issue)
            }
        }
    }
    
    /**
     * Returns the total number of method calls made to this mock.
     * Useful for verifying expected interaction patterns.
     */
    fun getTotalCallCount(): Int {
        return saveCallCount + deleteCallCount + findCallCount
    }
    
    /**
     * Helper method to simulate repository exceptions for testing error handling.
     * Set this to throw specific exceptions during save operations.
     */
    var saveException: Exception? = null
    var findException: Exception? = null
    var deleteException: Exception? = null
    
    /**
     * Method to configure the mock to throw exceptions for testing error paths.
     */
    fun throwOnSave(exception: Exception) {
        saveException = exception
    }
    
    fun throwOnFind(exception: Exception) {
        findException = exception
    }
    
    fun throwOnDelete(exception: Exception) {
        deleteException = exception
    }
}