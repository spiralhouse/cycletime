package io.spiralhouse.cycletime.accounts.tenancy

import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ProjectNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectSummary
import io.spiralhouse.cycletime.domain.repositories.Slice
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.domain.valueobjects.ProjectStatus
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import kotlinx.datetime.Instant
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update

/** A [ProjectRepository] that shows and changes only the caller's teams' projects. */
class TenantScopedProjectRepository(
    private val inner: ProjectRepository,
    private val tenancy: Tenancy
) : ProjectRepository {

    private suspend fun List<Project>.visible(): List<Project> {
        val mine = tenancy.projects()
        return filter { it.id.value in mine }
    }

    private suspend fun Project?.ifVisible(): Project? = this?.takeIf { it.id.value in tenancy.projects() }

    /** The team of a project the caller may change. */
    private suspend fun writableTeam(id: ProjectId): String {
        val team = tenancy.projects()[id.value] ?: throw ProjectNotFoundException(id.value)
        tenancy.requireWritable(team)
        return team
    }

    override suspend fun findById(id: ProjectId) = inner.findById(id).ifVisible()
    override suspend fun findIncludingDeleted(id: ProjectId) = inner.findIncludingDeleted(id).ifVisible()
    // Keys are unique per team, so the lookup is among the caller's own projects.
    override suspend fun findByKey(key: String) =
        (findAll() + findDeleted()).firstOrNull { it.key.equals(key, ignoreCase = true) }

    override suspend fun findByStatus(status: ProjectStatus) = inner.findByStatus(status).visible()
    override suspend fun findAll() = inner.findAll().visible()
    override suspend fun findDeleted() = inner.findDeleted().visible()
    override suspend fun findDeletedBefore(cutoffDate: Instant) = inner.findDeletedBefore(cutoffDate).visible()
    override suspend fun exists(id: ProjectId) = id.value in tenancy.projects() && inner.exists(id)

    override suspend fun keys(): Map<ProjectId, String> {
        val mine = tenancy.projects()
        return inner.keys().filterKeys { it.value in mine }
    }

    override suspend fun page(text: String?, offset: Int, limit: Int, among: Set<ProjectId>?): Slice<ProjectSummary> {
        val mine = tenancy.projects().keys.mapTo(HashSet()) { ProjectId(it) }
        return inner.page(text, offset, limit, among?.intersect(mine) ?: mine)
    }

    override suspend fun save(project: Project) = tenancy.tx {
        val id = project.id.value
        val known = ProjectsTable.selectAll().where { ProjectsTable.id eq id }.count() > 0
        val team = if (known) writableTeam(project.id) else teamForNewProject()
        requireIssuesOfThisProject(project, team)
        inner.save(project)
        if (!known) {
            ProjectsTable.update({ ProjectsTable.id eq id }) { it[teamId] = team }
        }
    }

    private suspend fun teamForNewProject(): String {
        val team = tenancy.teams().singleOrNull() ?: throw ValidationException(
            "Creating a project needs exactly one team: use an access token or agent sign-in for that team"
        )
        tenancy.requireWritable(team)
        return team
    }

    /** Saving a project attaches the issues it lists, so none may belong to someone else. */
    private suspend fun requireIssuesOfThisProject(project: Project, team: String) {
        if (project.issues.isEmpty()) return
        val mine = tenancy.projects()
        project.issues.map { it.value }.chunked(IN_LIST).forEach { ids ->
            IssuesTable.select(IssuesTable.id, IssuesTable.projectId)
                .where { IssuesTable.id inList ids }
                .forEach { row ->
                    if (mine[row[IssuesTable.projectId]] != team) {
                        throw IssueNotFoundException(row[IssuesTable.id].value)
                    }
                }
        }
    }

    override suspend fun delete(id: ProjectId) {
        writableTeam(id)
        inner.delete(id)
    }

    override suspend fun softDelete(id: ProjectId) {
        writableTeam(id)
        inner.softDelete(id)
    }

    override suspend fun restore(id: ProjectId) {
        writableTeam(id)
        inner.restore(id)
    }

    override suspend fun purge(id: ProjectId) {
        writableTeam(id)
        inner.purge(id)
    }

    override suspend fun purgeDeletedBefore(cutoffDate: Instant): Int = tenancy.tx {
        val doomed = findDeletedBefore(cutoffDate)
        doomed.forEach { project ->
            writableTeam(project.id)
            IssuesTable.select(IssuesTable.id).where { IssuesTable.projectId eq project.id.value }.count()
                .let { if (it > 0) throw ValidationException("Purge the issues of ${project.name} first") }
            inner.purge(project.id)
        }
        doomed.size
    }

    private companion object {
        const val IN_LIST = 500
    }
}
