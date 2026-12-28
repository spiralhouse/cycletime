package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.application.dto.ListPage
import io.spiralhouse.cycletime.application.commands.UpdateIssueCommand
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.dashboard.dto.IssueViewDTO
import io.spiralhouse.cycletime.dashboard.dto.ProjectHierarchyDTO
import io.spiralhouse.cycletime.dashboard.dto.ProjectViewDTO
import io.spiralhouse.cycletime.dashboard.mappers.DashboardMapper
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectSummary
import io.spiralhouse.cycletime.domain.repositories.Slice
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.coroutines.withContext
import java.util.UUID

/** How many tasks (issues without subtasks) are over, and how many there are. */
data class Progress(val done: Int, val canceled: Int, val total: Int) {
    val finished: Int get() = done + canceled

    companion object {
        fun of(tasks: Collection<Issue>) = of(tasks.groupingBy { it.status }.eachCount())

        fun of(counts: Map<IssueStatus, Int>) =
            Progress(counts[IssueStatus.DONE] ?: 0, counts[IssueStatus.CANCELED] ?: 0, counts.values.sum())
    }
}

data class ProjectRow(val project: ProjectSummary, val progress: Progress)

/** Who is on a started task: this user from the dashboard, another live session, or nobody any more. */
sealed interface Worker {
    data object Self : Worker

    /** @property name null when the page may not or cannot say who it is */
    data class Other(val name: String?, val via: String?) : Worker
    data object Nobody : Worker
}

data class ProjectOverview(
    val project: Project,
    val board: Board,
    /** What the next agent to ask would be given. */
    val next: NextTaskResult,
    val progress: Progress,
    val started: Slice<Pair<Issue, Worker>>,
    /** The issues without a parent, each with the progress of the tasks under it. */
    val top: Slice<Pair<Issue, Progress>>
)

/** One page of a project's issues. [board] knows their blockers and parents, and nothing else. */
data class IssueList(
    val project: Project,
    val query: IssueQuery,
    val issues: Slice<Issue>,
    val board: Board,
    val labels: List<String>
)

data class ProjectBoard(
    val project: Project,
    val board: Board,
    val columns: Map<IssueStatus, Slice<Issue>>,
    val canceled: Int
)

data class IssueDetails(val project: Project?, val issue: Issue, val board: Board, val worker: Worker)

/** What the dashboard shows. Everything is read afresh, so it is what an agent would see now. */
class DashboardApplicationService(
    private val projectRepository: ProjectRepository,
    private val issueRepository: IssueRepository,
    private val unitOfWork: UnitOfWork,
    private val issues: IssueApplicationService,
    private val nextTasks: NextTaskService,
    private val agentState: AgentStateRepository,
    private val timeProvider: TimeProvider
) {
    suspend fun projects(text: String?, offset: Int, limit: Int): Slice<ProjectRow> = unitOfWork.execute {
        val page = projectRepository.page(text, offset, limit)
        val counts = issueRepository.taskCounts(page.items.map { it.id })
        Slice(page.items.map { ProjectRow(it, Progress.of(counts[it.id].orEmpty())) }, page.total)
    }

    /** The project with this key or id. */
    suspend fun findProject(ref: String): Project? = unitOfWork.execute {
        if (isUuid(ref)) {
            projectRepository.findById(ProjectId.fromString(ref))
        } else {
            projectRepository.findByKey(ref.uppercase())
        }
    }

    suspend fun overview(project: Project): ProjectOverview {
        // Asked as nobody in particular: work that someone holds is not on offer.
        val next = asSession(ONLOOKER) { nextTasks.next(project.id, claim = false) }
        val graph = next.graph
        val mine = graph.byId.values.filter { it.projectId == project.id }
        val tasks = mine.filter { graph.isLeaf(it) }
        val top = mine.filter { it.parentId == null || it.parentId !in graph.byId }.sortedWith(TaskGraph.projectOrder)
        val started = tasks.filter { it.status == IssueStatus.IN_PROGRESS }.sortedWith(TaskGraph.projectOrder)
        val worker = workers(started.take(MAX_TOP))
        return ProjectOverview(
            project = project,
            board = Board(graph, issues.prefixes()),
            next = next,
            progress = Progress.of(tasks),
            started = Slice(started.take(MAX_TOP).map { it to worker(it) }, started.size),
            top = Slice(top.take(MAX_TOP).map { it to Progress.of(tasksUnder(graph, it)) }, top.size)
        )
    }

    suspend fun issues(project: Project, query: IssueQuery): IssueList = unitOfWork.execute {
        var page = issueRepository.page(query)
        var shown = query
        if (page.items.isEmpty() && page.total > 0) {
            // Past the end, because the list got shorter: show the last page there is.
            shown = query.copy(offset = (page.total - 1) / query.limit * query.limit)
            page = issueRepository.page(shown)
        }
        IssueList(
            project, shown, page,
            Board(TaskGraph(withSurroundings(page.items)), issues.prefixes()),
            issueRepository.labels(project.id)
        )
    }

    suspend fun board(project: Project): ProjectBoard {
        val board = issues.board()
        val graph = board.graph
        val tasks = graph.byId.values.filter { it.projectId == project.id && graph.isLeaf(it) }
        val asPicked = compareByDescending<Issue> { graph.urgency(it).priority.level }.then(TaskGraph.projectOrder)
        val latest = compareByDescending<Issue> { it.updatedAt }.then(TaskGraph.projectOrder)
        val byStatus = tasks.groupBy { it.status }
        return ProjectBoard(
            project,
            board,
            COLUMNS.associateWith { status ->
                val column = byStatus[status].orEmpty()
                val order = if (status == IssueStatus.DONE) latest else asPicked
                Slice(column.sortedWith(order).take(MAX_CARDS), column.size)
            },
            canceled = byStatus[IssueStatus.CANCELED].orEmpty().size
        )
    }

    suspend fun issue(id: IssueId): IssueDetails? {
        val board = issues.board()
        if (id !in board.graph.byId) return null
        val issue = unitOfWork.execute { issueRepository.findById(id) } ?: return null
        val project = issue.projectId?.let { unitOfWork.execute { projectRepository.findById(it) } }
        return IssueDetails(project, issue, board, workers(listOf(issue))(issue))
    }

    /**
     * Moves a task by the same rules an agent works under. Starting it claims it for this user.
     * @param seen the status it had on the page; the move is refused when that is out of date
     * @param takeOverReason why this user takes a held task over; it overrides a hold and nothing else
     */
    suspend fun move(id: IssueId, seen: IssueStatus, to: IssueStatus, takeOverReason: String? = null) {
        asSession(self()) {
            issues.updateIssue(
                UpdateIssueCommand(
                    id = id, status = to, expectedStatus = seen,
                    force = takeOverReason != null, reason = takeOverReason, forceHoldOnly = true
                )
            )
        }
    }

    // The JSON API under /api/v1/dashboard

    suspend fun listProjects(page: ListPage): Slice<ProjectViewDTO> = unitOfWork.execute {
        val shown = projectRepository.page(null, page.offset, page.limit)
        val counts = issueRepository.issueCounts(shown.items.map { it.id })
        Slice(shown.items.map { DashboardMapper.toProjectView(it, counts[it.id] ?: 0) }, shown.total)
    }

    /** @throws IllegalArgumentException when there is no such project */
    suspend fun getProjectHierarchy(projectId: ProjectId, page: ListPage = ListPage()): ProjectHierarchyDTO =
        unitOfWork.execute {
            val project = requireNotNull(projectRepository.findById(projectId)) {
                "Project not found: ${projectId.value}"
            }
            val all = issueRepository.findOutlines().filter { it.projectId == projectId }
                .sortedWith(TaskGraph.projectOrder)
            DashboardMapper.toProjectHierarchy(project, all, page)
        }

    /** @throws IllegalArgumentException when there is no such story */
    suspend fun getStorySubtasks(storyId: IssueId, page: ListPage = ListPage()): Slice<IssueViewDTO> =
        unitOfWork.execute {
            val story = issueRepository.findById(storyId)?.takeIf { it.type == IssueType.STORY }
            requireNotNull(story) { "Story not found: ${storyId.value}" }
            val shown = issueRepository.page(
                IssueQuery(projectId = null, parentId = storyId, offset = page.offset, limit = page.limit)
            )
            Slice(DashboardMapper.toIssueViews(shown.items), shown.total)
        }

    /** [shown] with their ancestors and everything that blocks any of these. */
    private suspend fun withSurroundings(shown: List<Issue>): Collection<Issue> {
        val known = shown.associateByTo(LinkedHashMap()) { it.id }
        var missing = shown.mapNotNull { it.parentId }.filter { it !in known }
        while (missing.isNotEmpty()) {
            val parents = issueRepository.findByIds(missing)
            parents.forEach { known[it.id] = it }
            missing = parents.mapNotNull { it.parentId }.filter { it !in known }
        }
        val blockers = known.values.flatMap { it.blockedBy }.filter { it !in known }
        if (blockers.isNotEmpty()) issueRepository.findByIds(blockers).forEach { known[it.id] = it }
        return known.values
    }

    private fun tasksUnder(graph: TaskGraph, issue: Issue): List<Issue> {
        val children = graph.children(issue)
        return if (children.isEmpty()) listOf(issue) else children.flatMap { tasksUnder(graph, it) }
    }

    private suspend fun workers(tasks: List<Issue>): (Issue) -> Worker {
        val self = self()
        val held = unitOfWork.execute { heldByOthers(tasks, self, agentState, timeProvider) }
        return {
            when {
                it.claimedBy == self && !it.isInterrupted -> Worker.Self
                else -> held[it.id]?.let { hold -> Worker.Other(hold.who, hold.via) } ?: Worker.Nobody
            }
        }
    }

    /** The name this user's own claims carry. */
    private suspend fun self(): String = "$DASHBOARD_SESSION${currentRequestContext()?.principal?.userId ?: "unknown"}"

    private suspend fun <T> asSession(session: String, block: suspend () -> T): T {
        val context = checkNotNull(currentRequestContext()) { "The dashboard needs a signed-in user" }
        return withContext(context.copy(clientSession = session)) { block() }
    }

    companion object {
        /** The board's columns. Canceled tasks are not work any more, so the board only counts them. */
        val COLUMNS = IssueStatus.entries - IssueStatus.CANCELED
        const val MAX_CARDS = 50
        const val MAX_TOP = 50
        private const val ONLOOKER = "dashboard-onlooker"

        fun isUuid(value: String): Boolean = runCatching { UUID.fromString(value) }.isSuccess
    }
}
