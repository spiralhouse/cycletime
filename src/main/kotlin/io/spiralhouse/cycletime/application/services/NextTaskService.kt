package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.application.context.currentCaller
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.NextTaskRule
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.coroutines.sync.withLock

/** A task that cannot be worked on now: what it waits for, or else why ([note]). */
data class Waiting(val issue: Issue, val blockers: List<Issue>, val note: String?)

data class NextTaskResult(
    val choice: NextTaskRule.Choice?,
    val graph: TaskGraph,
    /** When nothing is ready: the unfinished tasks and what holds them. */
    val waiting: List<Waiting> = emptyList(),
    /** Leaf tasks of the project that are not finished, and all of them. */
    val unfinished: Int = 0,
    val total: Int = 0
)

/**
 * Picks the next task with [NextTaskRule] and claims it in the same locked transaction, so two
 * sessions asking at once never get the same one.
 */
class NextTaskService(
    private val issueRepository: IssueRepository,
    private val agentState: AgentStateRepository,
    private val unitOfWork: UnitOfWork,
    private val timeProvider: TimeProvider
) {
    /** @param claim false only looks, for status summaries */
    suspend fun next(projectId: ProjectId, claim: Boolean = true): NextTaskResult {
        val caller = currentCaller()
        return graphLock.withLock {
            unitOfWork.execute {
                val graph = TaskGraph(issueRepository.findAll())
                val held = heldByOthers(graph.byId.values, caller, agentState, timeProvider)
                val choice = NextTaskRule.choose(graph, projectId, caller, held)
                if (claim) reserve(graph, choice?.issue, caller)
                val leaves = graph.byId.values.filter { it.projectId == projectId && graph.isLeaf(it) }
                val open = leaves.filter { !it.isFinished }
                NextTaskResult(
                    choice = choice,
                    graph = graph,
                    waiting = if (choice == null) explain(graph, open, held) else emptyList(),
                    unfinished = open.size,
                    total = leaves.size
                )
            }
        }
    }

    /** Frees everything a session holds, for when it ends. Started work is then offered for resuming. */
    suspend fun release(session: String) {
        graphLock.withLock {
            unitOfWork.execute {
                issueRepository.findAll().filter { it.claimedBy == session }.forEach {
                    it.releaseClaim()
                    issueRepository.save(it)
                }
            }
        }
    }

    /** Claims [chosen] and drops the caller's earlier reservations that it never started. */
    private suspend fun reserve(graph: TaskGraph, chosen: Issue?, caller: String) {
        graph.byId.values
            .filter { it.claimedBy == caller && it.id != chosen?.id && it.status != IssueStatus.IN_PROGRESS }
            .forEach {
                it.releaseClaim()
                issueRepository.save(it)
            }
        if (chosen != null) {
            chosen.claim(caller)
            issueRepository.save(chosen)
        }
    }

    private fun explain(graph: TaskGraph, open: List<Issue>, held: (Issue) -> Boolean): List<Waiting> =
        open.sortedWith(compareByDescending<Issue> { graph.urgency(it).priority.level }.then(TaskGraph.projectOrder))
            .map { issue ->
                val parent = graph.heldByAncestor(issue)
                val blockers = graph.openBlockers(issue)
                val note = when {
                    issue.blockedReason != null -> "marked blocked: ${issue.blockedReason}"
                    parent != null -> parent.blockedReason?.let { "parent is blocked: $it" } ?: "parent is canceled"
                    blockers.isNotEmpty() -> null
                    issue.status == IssueStatus.IN_REVIEW -> "in review"
                    held(issue) -> "another session is working on it"
                    else -> "not ready"
                }
                Waiting(issue, blockers, note)
            }
}
