package io.spiralhouse.cycletime.accounts.tenancy

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ProjectNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.Slice
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.datetime.Instant

/**
 * An [IssueRepository] that shows and changes only issues in the caller's teams' projects. An issue
 * without a project belongs to no team, so a team server neither shows nor stores one. A parent or
 * blocker must be in the same team, so no link ever crosses teams.
 */
class TenantScopedIssueRepository(
    private val inner: IssueRepository,
    private val tenancy: Tenancy
) : IssueRepository {

    private suspend fun List<Issue>.visible(): List<Issue> {
        if (isEmpty()) return this
        val mine = tenancy.projects()
        return filter { it.projectId?.value in mine }
    }

    private suspend fun Issue?.ifVisible(): Issue? = this?.takeIf { it.projectId?.value in tenancy.projects() }

    override suspend fun findById(id: IssueId) = inner.findById(id).ifVisible()
    override suspend fun findIncludingDeleted(id: IssueId) = inner.findIncludingDeleted(id).ifVisible()
    override suspend fun exists(id: IssueId) = findById(id) != null
    override suspend fun findByParent(parentId: IssueId) = inner.findByParent(parentId).visible()
    override suspend fun findByAssignee(assigneeId: String) = inner.findByAssignee(assigneeId).visible()
    override suspend fun findByStatus(status: IssueStatus) = inner.findByStatus(status).visible()
    override suspend fun findByType(type: IssueType) = inner.findByType(type).visible()
    override suspend fun findDeleted() = inner.findDeleted().visible()
    override suspend fun findDeletedBefore(cutoffDate: Instant) = inner.findDeletedBefore(cutoffDate).visible()

    override suspend fun findByProject(projectId: ProjectId) =
        if (projectId.value in tenancy.projects()) inner.findByProject(projectId) else emptyList()

    override suspend fun findByNumber(projectId: ProjectId, number: Int) =
        if (projectId.value in tenancy.projects()) inner.findByNumber(projectId, number) else null

    override suspend fun findAll() = tenancy.projects().keys.flatMap { inner.findByProject(ProjectId(it)) }

    override suspend fun findOutlines(): List<Issue> = inner.findOutlines().visible()
    override suspend fun findDeletedOutlines(): List<Issue> = inner.findDeletedOutlines().visible()

    override suspend fun findByIds(ids: Collection<IssueId>) = inner.findByIds(ids).visible()

    override suspend fun page(query: IssueQuery): Slice<Issue> {
        val mine = tenancy.projects().keys.mapTo(HashSet()) { ProjectId(it) }
        return inner.page(query.copy(among = query.among?.intersect(mine) ?: mine))
    }

    override suspend fun descriptionsContaining(projectId: ProjectId?, text: String): Set<IssueId> {
        val mine = tenancy.projects().keys
        val asked = if (projectId == null) mine else listOf(projectId.value).filter { it in mine }
        return asked.flatMapTo(HashSet()) { inner.descriptionsContaining(ProjectId(it), text) }
    }

    override suspend fun issueCounts(projectIds: Collection<ProjectId>) = ownOnly(projectIds).let { own ->
        val counts = inner.issueCounts(own)
        projectIds.associateWith { counts[it] ?: 0 }
    }

    override suspend fun taskCounts(projectIds: Collection<ProjectId>) = ownOnly(projectIds).let { own ->
        val counts = inner.taskCounts(own)
        projectIds.associateWith { counts[it].orEmpty() }
    }

    override suspend fun labels(projectId: ProjectId): List<String> =
        if (projectId.value in tenancy.projects()) inner.labels(projectId) else emptyList()

    private suspend fun ownOnly(projectIds: Collection<ProjectId>): List<ProjectId> {
        val mine = tenancy.projects()
        return projectIds.filter { it.value in mine }
    }

    override suspend fun save(issue: Issue) = tenancy.tx {
        check(listOf(issue))
        inner.save(issue)
    }

    override suspend fun saveAll(issues: List<Issue>) = tenancy.tx {
        check(issues)
        inner.saveAll(issues)
    }

    /**
     * Refuses the whole write unless every issue, where it is now and where it is going, and every
     * issue it links to, belongs to one team the caller may change.
     */
    private suspend fun check(issues: List<Issue>) {
        val mine = tenancy.projects()
        val batch = issues.associate { it.id to mine[it.projectId?.value] }
        for (issue in issues) {
            val team = batch[issue.id] ?: throw when (val project = issue.projectId) {
                null -> ValidationException("On a team server every task belongs to a project")
                else -> ProjectNotFoundException(project.value)
            }
            tenancy.requireWritable(team)
            val stored = inner.findIncludingDeleted(issue.id)
            if (stored != null && mine[stored.projectId?.value] != team) {
                throw IssueNotFoundException(issue.id.value)
            }
            for (linked in listOfNotNull(issue.parentId) + issue.blockedBy) {
                val linkedTeam = batch[linked] ?: mine[inner.findIncludingDeleted(linked)?.projectId?.value]
                if (linkedTeam != team) throw IssueNotFoundException(linked.value)
            }
        }
    }

    private suspend fun requireWritable(id: IssueId) {
        val project = inner.findIncludingDeleted(id)?.projectId?.value
        val team = tenancy.projects()[project] ?: throw IssueNotFoundException(id.value)
        tenancy.requireWritable(team)
    }

    override suspend fun delete(id: IssueId) {
        requireWritable(id)
        inner.delete(id)
    }

    override suspend fun softDelete(id: IssueId) {
        requireWritable(id)
        inner.softDelete(id)
    }

    override suspend fun restore(id: IssueId) {
        requireWritable(id)
        inner.restore(id)
    }

    override suspend fun purge(id: IssueId) {
        requireWritable(id)
        inner.purge(id)
    }

    override suspend fun purgeDeletedBefore(cutoffDate: Instant): Int = tenancy.tx {
        // Children go before their parents, which the foreign key requires.
        val doomed = findDeletedBefore(cutoffDate)
        val byId = doomed.associateBy { it.id }
        fun depth(issue: Issue): Int = issue.parentId?.let { byId[it] }?.let { 1 + depth(it) } ?: 0
        doomed.sortedByDescending(::depth).forEach { purge(it.id) }
        doomed.size
    }
}
