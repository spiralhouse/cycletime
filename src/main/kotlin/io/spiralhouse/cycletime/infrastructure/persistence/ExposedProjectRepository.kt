package io.spiralhouse.cycletime.infrastructure.persistence

import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectSummary
import io.spiralhouse.cycletime.domain.repositories.Slice
import io.spiralhouse.cycletime.domain.entities.ProjectSnapshot
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.exceptions.ProjectNotFoundException
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.WorkspacesTable
import io.spiralhouse.cycletime.infrastructure.database.SessionStatesTable
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.IssueDependenciesTable
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.slf4j.LoggerFactory

/**
 * Repository implementation for Project entities using Exposed ORM.
 *
 * Provides persistence operations for Project aggregates, handling
 * the conversion between domain entities and database records.
 * Uses the snapshot pattern for reconstitution.
 *
 * ## Thread-Safety Guarantees
 * 
 * This repository is **thread-safe** and designed for singleton scope in DI:
 * - All instance properties are immutable (timeProvider, database)
 * - Each operation runs in its own transaction context via dbQuery()
 * - No mutable state is maintained between operations
 * - Exposed ORM handles connection pooling and transaction isolation
 * 
 * ## Concurrency Model
 * 
 * - **Isolation Level**: SERIALIZABLE (configured in DatabaseConfig)
 * - **Transaction Reuse**: Participates in existing transactions when called from UnitOfWork
 * - **Connection Pooling**: Managed by HikariCP with configurable pool size
 * - **Lock Timeout**: 5 seconds for H2 (prevents deadlocks)
 *
 * @property timeProvider The time provider for entity reconstitution (immutable)
 * @property database Optional database instance for testing (immutable)
 */
@ThreadSafe // Documenting thread-safety guarantee
class ExposedProjectRepository(
    timeProvider: TimeProvider = SystemTimeProvider(),
    database: Database
) : BaseExposedRepository(timeProvider, database), ProjectRepository {

    companion object {
        private val logger = LoggerFactory.getLogger(ExposedProjectRepository::class.java)

        /**
         * Whether restoring a project also restores the issues that the same deletion removed.
         * ADR-008 says children are not auto-restored; see its note before changing this.
         */
        private val restoresIssuesWithProject = true
    }

    /**
     * Finds a project by its unique identifier.
     * Excludes soft-deleted projects.
     *
     * @param id The project ID to search for
     * @return The project if found and not deleted, null otherwise
     */
    override suspend fun findById(id: ProjectId): Project? = dbQuery {
        ProjectsTable
            .selectAll()
            .where {
                (ProjectsTable.id eq id.value) and
                (ProjectsTable.deletedAt.isNull())
            }
            .singleOrNull()
            ?.toProject()
    }

    /**
     * Finds all projects with the specified status.
     * Excludes soft-deleted projects.
     * Uses batch loading to avoid N+1 query issues.
     *
     * @param status The project status to filter by
     * @return List of projects matching the status (excluding deleted)
     */
    override suspend fun findByStatus(status: ProjectStatus): List<Project> = dbQuery {
        val projectRows = ProjectsTable
            .selectAll()
            .where {
                (ProjectsTable.status eq status.value) and
                (ProjectsTable.deletedAt.isNull())
            }
            .toList()
        
        // Batch load all issues for these projects
        val projectIds = projectRows.map { it[ProjectsTable.id].value }
        val issueMap = loadProjectIssueIdsBatch(projectIds)
        
        // Convert rows to projects with their issues
        projectRows.map { row ->
            val projectId = row[ProjectsTable.id].value
            val issues = issueMap[projectId] ?: emptyList()
            row.toProjectWithIssues(issues)
        }
    }

    /**
     * Retrieves all projects from the repository.
     * Excludes soft-deleted projects.
     * Uses batch loading to avoid N+1 query issues.
     *
     * @return List of all active projects (excluding deleted)
     */
    override suspend fun findAll(): List<Project> = dbQuery {
        val projectRows = ProjectsTable
            .selectAll()
            .where { ProjectsTable.deletedAt.isNull() }
            .toList()
        
        // Batch load all issues for these projects
        val projectIds = projectRows.map { it[ProjectsTable.id].value }
        val issueMap = loadProjectIssueIdsBatch(projectIds)
        
        // Convert rows to projects with their issues
        projectRows.map { row ->
            val projectId = row[ProjectsTable.id].value
            val issues = issueMap[projectId] ?: emptyList()
            row.toProjectWithIssues(issues)
        }
    }

    /**
     * Persists a project to the repository.
     * Updates existing projects or inserts new ones based on ID existence.
     *
     * @param project The project to save
     * @throws Exception if database operation fails
     */
    override suspend fun save(project: Project) {
        dbQuery {
            val exists = checkProjectExists(project.id)

            if (exists) {
                updateProject(project)
            } else {
                insertProject(project)
            }
        }
    }

    /**
     * Updates an existing project in the database.
     *
     * @param project The project to update
     */
    private fun updateProject(project: Project) {
        ProjectsTable.update({ ProjectsTable.id eq project.id.value }) {
            it[name] = project.name
            it[description] = project.description
            it[status] = project.status.value
            it[updatedAt] = project.updatedAt
        }

        // Update issue associations
        persistProjectIssues(project)
    }

    /**
     * Inserts a new project into the database.
     *
     * @param project The project to insert
     */
    private fun insertProject(project: Project) {
        ProjectsTable.insert {
            it[id] = EntityID(project.id.value, ProjectsTable)
            it[key] = project.key
            it[name] = project.name
            it[description] = project.description
            it[status] = project.status.value
            it[createdAt] = project.createdAt
            it[updatedAt] = project.updatedAt
        }

        // Persist issue associations
        persistProjectIssues(project)
    }

    /**
     * Deletes a project from the repository.
     *
     * @param id The ID of the project to delete
     */
    override suspend fun delete(id: ProjectId) {
        dbQuery {
            // Note: Issue cleanup should be handled by IssueRepository
            // Only delete the project record itself
            ProjectsTable.deleteWhere { ProjectsTable.id eq id.value }
        }
    }

    /**
     * Checks if a project exists in the repository.
     * Excludes soft-deleted projects.
     *
     * @param id The project ID to check
     * @return true if the project exists and is not deleted, false otherwise
     */
    override suspend fun exists(id: ProjectId): Boolean = dbQuery {
        ProjectsTable
            .select(ProjectsTable.id)
            .where {
                (ProjectsTable.id eq id.value) and
                (ProjectsTable.deletedAt.isNull())
            }
            .limit(1)
            .count() > 0
    }

    /**
     * Soft-deletes a project by setting deleted_at timestamp.
     * Cascades deletion to all contained issues in a single transaction.
     *
     * @param id The project ID to soft-delete
     * @throws ProjectNotFoundException if project does not exist
     */
    override suspend fun softDelete(id: ProjectId) {
        dbQuery {
            // 1. Verify project exists (throw exception if not)
            val row = ProjectsTable
                .selectAll()
                .where { ProjectsTable.id eq id.value }
                .singleOrNull() ?: throw ProjectNotFoundException(id.value)

            // The first deletion time stays: the days of restoring count from it, and restore
            // finds that deletion's issues by it.
            if (row[ProjectsTable.deletedAt] != null) return@dbQuery

            // 2. Set deleted_at timestamp on project
            val now = timeProvider.now()
            ProjectsTable.update({ ProjectsTable.id eq id.value }) {
                it[deletedAt] = now
            }

            // 3. CASCADE: Batch update all contained issues
            // Issues deleted earlier keep their own deletion time.
            val cascadeCount = IssuesTable.update({
                (IssuesTable.projectId eq id.value) and IssuesTable.deletedAt.isNull()
            }) {
                it[deletedAt] = now
            }

            // 4. Audit logging
            logger.info("Soft-deleted project ${id.value} with $cascadeCount issues")
        }
    }

    /**
     * Restores a soft-deleted project together with the issues that were deleted with it.
     * Restoring a live project does nothing.
     *
     * @param id The project ID to restore
     */
    override suspend fun restore(id: ProjectId) {
        dbQuery {
            val deletedWith = ProjectsTable
                .selectAll()
                .where { ProjectsTable.id eq id.value }
                .singleOrNull()
                ?.get(ProjectsTable.deletedAt) ?: return@dbQuery

            val issues = if (!restoresIssuesWithProject) 0 else IssuesTable.update({
                (IssuesTable.projectId eq id.value) and (IssuesTable.deletedAt eq deletedWith)
            }) {
                it[deletedAt] = null
            }
            ProjectsTable.update({ ProjectsTable.id eq id.value }) {
                it[deletedAt] = null
            }
            logger.info("Restored project ${id.value} with $issues issues")
        }
    }

    /**
     * Finds all soft-deleted projects.
     * Uses batch loading to avoid N+1 query issues.
     *
     * @return List of deleted projects
     */
    override suspend fun findDeleted(): List<Project> = dbQuery {
        val projectRows = ProjectsTable
            .selectAll()
            .where { ProjectsTable.deletedAt.isNotNull() }
            .orderBy(ProjectsTable.deletedAt to SortOrder.DESC)
            .toList()

        // Batch load all issues for these projects
        val projectIds = projectRows.map { it[ProjectsTable.id].value }
        val issueMap = loadProjectIssueIdsBatch(projectIds)

        // Convert rows to projects with their issues
        projectRows.map { row ->
            val projectId = row[ProjectsTable.id].value
            val issues = issueMap[projectId] ?: emptyList()
            row.toProjectWithIssues(issues)
        }
    }

    /**
     * Finds a project by ID, including soft-deleted projects.
     *
     * @param id The project ID to find
     * @return The project if found (including deleted), null otherwise
     */
    override suspend fun findByKey(key: String): Project? = dbQuery {
        ProjectsTable
            .selectAll()
            .where { ProjectsTable.key eq key.uppercase() }
            .firstOrNull()
            ?.toProject()
    }

    override suspend fun keys(): Map<ProjectId, String> = dbQuery {
        ProjectsTable.select(ProjectsTable.id, ProjectsTable.key)
            .mapNotNull { row -> row[ProjectsTable.key]?.let { ProjectId(row[ProjectsTable.id].value) to it } }
            .toMap()
    }

    override suspend fun page(
        text: String?,
        offset: Int,
        limit: Int,
        among: Set<ProjectId>?
    ): Slice<ProjectSummary> = dbQuery {
        val matching = ProjectsTable.selectAll().where { ProjectsTable.deletedAt.isNull() }
        among?.let { ids -> matching.andWhere { ProjectsTable.id inList ids.map { it.value } } }
        text?.let {
            val pattern = containing(it.lowercase())
            matching.andWhere {
                (ProjectsTable.name.lowerCase() like pattern) or
                    (ProjectsTable.key.lowerCase() like pattern) or
                    (ProjectsTable.description.lowerCase() like pattern)
            }
        }
        val total = matching.count().toInt()
        val rows = matching
            .orderBy(ProjectsTable.name.lowerCase() to SortOrder.ASC, ProjectsTable.id to SortOrder.ASC)
            .limit(limit).offset(offset.toLong())
            .map {
                ProjectSummary(
                    id = ProjectId(it[ProjectsTable.id].value),
                    key = it[ProjectsTable.key],
                    name = it[ProjectsTable.name],
                    description = it[ProjectsTable.description],
                    status = ProjectStatus.fromString(it[ProjectsTable.status]),
                    updatedAt = it[ProjectsTable.updatedAt],
                    createdAt = it[ProjectsTable.createdAt]
                )
            }
        Slice(rows, total)
    }

    override suspend fun findIncludingDeleted(id: ProjectId): Project? = dbQuery {
        ProjectsTable
            .selectAll()
            .where { ProjectsTable.id eq id.value }
            .singleOrNull()
            ?.toProject()
    }

    /**
     * Converts a database row to a Project domain entity.
     *
     * @return The reconstituted Project entity
     */
    private fun ResultRow.toProject(): Project {
        // Use fromSnapshot method to reconstruct Project entity
        val snapshot = ProjectSnapshot(
            id = ProjectId(this[ProjectsTable.id].value),
            name = this[ProjectsTable.name],
            description = this[ProjectsTable.description],
            status = ProjectStatus.fromString(this[ProjectsTable.status]),
            issues = loadProjectIssueIds(this[ProjectsTable.id].value),
            createdAt = this[ProjectsTable.createdAt],
            updatedAt = this[ProjectsTable.updatedAt],
            deletedAt = this[ProjectsTable.deletedAt],
            key = this[ProjectsTable.key]
        )
        return Project.fromSnapshot(snapshot, timeProvider)
    }

    /**
     * Converts a database row to a Project domain entity with pre-loaded issues.
     * Used by batch loading methods to avoid N+1 queries.
     *
     * @param issues Pre-loaded list of issue IDs for this project
     * @return The reconstituted Project entity
     */
    private fun ResultRow.toProjectWithIssues(issues: List<IssueId>): Project {
        val snapshot = ProjectSnapshot(
            id = ProjectId(this[ProjectsTable.id].value),
            name = this[ProjectsTable.name],
            description = this[ProjectsTable.description],
            status = ProjectStatus.fromString(this[ProjectsTable.status]),
            issues = issues,
            createdAt = this[ProjectsTable.createdAt],
            updatedAt = this[ProjectsTable.updatedAt],
            deletedAt = this[ProjectsTable.deletedAt],
            key = this[ProjectsTable.key]
        )
        return Project.fromSnapshot(snapshot, timeProvider)
    }

    /**
     * Loads all issue IDs associated with a project.
     * 
     * ## Performance Optimization: Batch Loading Implementation
     * 
     * This method now supports both single and batch loading to avoid N+1 query issues.
     * When loading multiple projects, use the batch variant through findAll() and findByStatus().
     * 
     * **Performance Improvement**: 
     * - Single project: 2 queries (project + issues)
     * - Multiple projects: 2 queries total (all projects + all issues in batch)
     *
     * @param projectId The project ID to load issues for
     * @return List of issue IDs associated with the project
     */
    private fun loadProjectIssueIds(projectId: String): List<IssueId> {
        return IssuesTable
            .select(IssuesTable.id)
            .where { IssuesTable.projectId eq projectId }
            .map { row -> IssueId.fromString(row[IssuesTable.id].value) }
    }

    /**
     * Batch loads issue IDs for multiple projects in a single query.
     * Addresses the N+1 query performance issue.
     *
     * @param projectIds List of project IDs to load issues for
     * @return Map of project ID to list of issue IDs
     */
    private fun loadProjectIssueIdsBatch(projectIds: List<String>): Map<String, List<IssueId>> {
        if (projectIds.isEmpty()) return emptyMap()
        
        return IssuesTable
            .select(IssuesTable.id, IssuesTable.projectId)
            .where { IssuesTable.projectId inList projectIds }
            .mapNotNull { row ->
                // Filter out null project IDs (shouldn't happen with our WHERE clause)
                row[IssuesTable.projectId]?.let { projectId ->
                    projectId to IssueId.fromString(row[IssuesTable.id].value)
                }
            }
            .groupBy({ it.first }, { it.second })
    }

    /**
     * Makes the issues that point at this project match [Project.issues]. Issue rows are never
     * deleted here: one dropped from the list is only detached. An id with no row at all gets a
     * placeholder so the association survives.
     */
    private fun persistProjectIssues(project: Project) {
        val wanted = project.issues.map { it.value }.toSet()
        val attached = loadProjectIssueIds(project.id.value).map { it.value }.toSet()

        (attached - wanted).chunked(500).forEach { dropped ->
            IssuesTable.update({ IssuesTable.id inList dropped }) {
                it[projectId] = null
                it[number] = null
            }
        }

        (wanted - attached).forEach { issueId ->
            val updated = IssuesTable.update({ IssuesTable.id eq issueId }) {
                it[projectId] = project.id.value
                it[number] = null
            }
            if (updated == 0) {
                IssuesTable.insert {
                    it[id] = EntityID(issueId, IssuesTable)
                    it[projectId] = project.id.value
                    it[title] = "Issue $issueId"
                    it[type] = "subtask"
                    it[status] = "todo"
                    it[priority] = 0
                    it[createdAt] = project.createdAt
                    it[updatedAt] = project.updatedAt
                }
            }
        }
    }

    /**
     * Checks if a project exists in the database.
     *
     * @param id The project ID to check
     * @return true if the project exists, false otherwise
     */
    private fun checkProjectExists(id: ProjectId): Boolean {
        return checkExists(ProjectsTable) { ProjectsTable.id eq id.value }
    }

    /**
     * Finds all soft-deleted projects that were deleted before the specified cutoff date.
     * Used by the data retention service to identify projects eligible for permanent deletion.
     *
     * @param cutoffDate Only projects deleted before this timestamp are returned
     * @return List of projects eligible for permanent deletion
     */
    override suspend fun findDeletedBefore(cutoffDate: kotlinx.datetime.Instant): List<Project> = dbQuery {
        val projectRows = ProjectsTable
            .selectAll()
            .where {
                ProjectsTable.deletedAt.isNotNull() and
                (ProjectsTable.deletedAt less cutoffDate)
            }
            .toList()

        // Batch load all issues for these projects
        val projectIds = projectRows.map { it[ProjectsTable.id].value }
        val issueMap = loadProjectIssueIdsBatch(projectIds)

        // Convert rows to projects with their issues
        projectRows.map { row ->
            val projectId = row[ProjectsTable.id].value
            val issues = issueMap[projectId] ?: emptyList()
            row.toProjectWithIssues(issues)
        }
    }

    /**
     * Permanently deletes a project from the database (hard delete).
     *
     * This operation is IRREVERSIBLE. Uses SQL DELETE, not UPDATE.
     * Caller must ensure child entities are purged first.
     *
     * @param id The project ID to permanently delete
     */
    override suspend fun purge(id: ProjectId) {
        dbQuery { purgeRows(id.value) }
    }

    /** Removes the project and everything that refers to it, children first. Returns issues removed. */
    private fun purgeRows(projectId: String): Int {
        val issues = IssuesTable
            .select(IssuesTable.id)
            .where { IssuesTable.projectId eq projectId }
            .map { it[IssuesTable.id].value }
        issues.chunked(500).forEach { ids ->
            IssueDependenciesTable.deleteWhere {
                (IssueDependenciesTable.blockerId inList ids) or (IssueDependenciesTable.blockedId inList ids)
            }
            IssueLabelsTable.deleteWhere { IssueLabelsTable.issueId inList ids }
            IssuesTable.update({ IssuesTable.parentId inList ids }) { it[parentId] = null }
        }
        IssuesTable.deleteWhere { IssuesTable.projectId eq projectId }
        SessionStatesTable.update({ SessionStatesTable.projectId eq projectId }) {
            it[SessionStatesTable.projectId] = null
        }
        WorkspacesTable.deleteWhere { WorkspacesTable.projectId eq projectId }
        ProjectsTable.deleteWhere { ProjectsTable.id eq projectId }
        return issues.size
    }

    /**
     * Permanently deletes all soft-deleted projects that were deleted before the cutoff date.
     *
     * Implements cascade logic: deletes all child issues FIRST, then deletes projects.
     * This maintains referential integrity and prevents orphaned records.
     *
     * @param cutoffDate Only projects deleted before this timestamp are purged
     * @return Number of projects permanently deleted
     */
    override suspend fun purgeDeletedBefore(cutoffDate: kotlinx.datetime.Instant): Int {
        return dbQuery {
            val projects = findDeletedBefore(cutoffDate)

            var totalIssuesDeleted = 0
            projects.forEach { project -> totalIssuesDeleted += purgeRows(project.id.value) }

            logger.info("Purged ${projects.size} projects ($totalIssuesDeleted cascaded issues) deleted before $cutoffDate")
            projects.size
        }
    }

}
