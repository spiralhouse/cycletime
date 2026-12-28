package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.application.context.currentCaller
import io.spiralhouse.cycletime.application.context.endedSessionName
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.NextTaskRule
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.coroutines.sync.withLock

/** A task that cannot be worked on now: what it waits for, or else why ([note]). */
data class Waiting(val issue: Issue, val blockers: List<Issue>, val note: String?)

data class NextTaskResult(
    val choice: NextTaskRule.Choice?,
    /** Of every issue, without descriptions. */
    val graph: TaskGraph,
    /** When nothing is ready: the unfinished tasks and what holds them. */
    val waiting: List<Waiting> = emptyList(),
    /** Leaf tasks of the project that are not finished, and all of them. */
    val unfinished: Int = 0,
    val total: Int = 0,
    /** Tasks of the project that other live sessions are working on, each with whose session it is. */
    val othersInProgress: List<Pair<Issue, String>> = emptyList(),
    /** The description of the chosen task. */
    val description: String? = null,
    /** Started by another session of the caller's person that cannot say when it is over. */
    val leftInOwnSessions: List<Issue> = emptyList()
) {
    /** Why [choice] is the next task, in words. */
    fun why(board: Board): String? = choice?.let {
        when (it.why) {
            NextTaskRule.Why.RESUME_OWN -> "resume: you already have it in progress"
            NextTaskRule.Why.RESUME_INTERRUPTED ->
                "resume: interrupted, the session that had it ended or went quiet before finishing"
            NextTaskRule.Why.NEW -> {
                val urgency = graph.urgency(it.issue)
                val priority = urgency.priority.name.lowercase()
                when {
                    urgency.inheritedFrom != null ->
                        "$priority because ${board.key(urgency.inheritedFrom)} is waiting for it"
                    urgency.priority != Priority.NONE -> "most urgent ready task ($priority)"
                    else -> "first ready task in project order"
                }
            }
        }
    }
}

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
                val graph = TaskGraph(issueRepository.findOutlines())
                val held = heldByOthers(graph.byId.values, caller, agentState, timeProvider)
                val choice = NextTaskRule.choose(graph, projectId, caller) { it.id in held }
                if (claim) reserve(graph, choice?.issue, caller)
                val leaves = graph.byId.values.filter { it.projectId == projectId && graph.isLeaf(it) }
                val open = leaves.filter { !it.isFinished }
                NextTaskResult(
                    choice = choice,
                    graph = graph,
                    waiting = if (choice == null) explain(graph, open, held) else emptyList(),
                    unfinished = open.size,
                    total = leaves.size,
                    othersInProgress = open
                        .filter { it.status == IssueStatus.IN_PROGRESS && it.id in held && it.id != choice?.issue?.id }
                        .sortedWith(TaskGraph.projectOrder)
                        .map { it to (held.getValue(it.id).who ?: "another session") },
                    description = choice?.let { issueRepository.findById(it.issue.id)?.description },
                    leftInOwnSessions = open
                        .filter { it.status == IssueStatus.IN_PROGRESS && held[it.id]?.takeable == true }
                        .sortedWith(TaskGraph.projectOrder)
                )
            }
        }
    }

    /**
     * Ends a session's hold on its tasks, for when it finishes. Work it had started is offered
     * first to the next session, to be resumed.
     */
    suspend fun release(clientSession: String) =
        letGo(clientSession) { it.status != IssueStatus.IN_PROGRESS }

    /**
     * Like [release], for a session that died: everything it held, started or only offered,
     * comes first for the next session.
     */
    suspend fun interrupted(clientSession: String) = letGo(clientSession) { false }

    /**
     * The server ended this session itself. Its person's next session is offered what it had;
     * others only once its hold would have run out.
     */
    suspend fun ended(clientSession: String) {
        graphLock.withLock {
            unitOfWork.execute {
                val heard = agentState.lastActivity(listOf(clientSession))[clientSession]
                issueRepository.findOutlines().filter { it.claimedBy == clientSession }.forEach { issue ->
                    val since = issue.claimedAt ?: return@forEach
                    issue.moveClaim(endedSessionName(clientSession), listOfNotNull(since, heard).max())
                    issueRepository.save(issue)
                }
            }
        }
    }

    private suspend fun letGo(clientSession: String, forget: (Issue) -> Boolean) {
        graphLock.withLock {
            unitOfWork.execute {
                issueRepository.findOutlines().filter { it.claimedBy == clientSession }.forEach {
                    if (it.isFinished || forget(it)) it.releaseClaim() else it.interruptClaim()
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

    private fun explain(graph: TaskGraph, open: List<Issue>, held: Map<IssueId, Hold>): List<Waiting> =
        open.sortedWith(compareByDescending<Issue> { graph.urgency(it).priority.level }.then(TaskGraph.projectOrder))
            .map { issue ->
                val parent = graph.heldByAncestor(issue)
                val blockers = graph.openBlockers(issue)
                val note = when {
                    issue.blockedReason != null -> "marked blocked: ${issue.blockedReason}"
                    parent != null -> parent.blockedReason?.let { "parent is blocked: $it" } ?: "parent is canceled"
                    blockers.isNotEmpty() -> null
                    issue.status == IssueStatus.IN_REVIEW -> "in review"
                    else -> held[issue.id]?.note ?: "not ready"
                }
                Waiting(issue, blockers, note)
            }
}
