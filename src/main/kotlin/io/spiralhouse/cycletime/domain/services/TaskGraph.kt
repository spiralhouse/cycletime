package io.spiralhouse.cycletime.domain.services

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.Priority

/**
 * The live issues and how they depend on one another. Pure and deterministic: everything is
 * derived from the issues passed in, which must be the live (not deleted) ones. Blocker ids
 * that are not among them are ignored.
 */
class TaskGraph(issues: Collection<Issue>) {
    val byId: Map<IssueId, Issue> = issues.associateBy { it.id }

    private val childrenByParent: Map<IssueId?, List<Issue>> = issues.groupBy { it.parentId }

    private val blockedByBlocker: Map<IssueId, List<Issue>> by lazy {
        issues.flatMap { issue -> issue.blockedBy.map { it to issue } }.groupBy({ it.first }, { it.second })
    }

    fun children(issue: Issue): List<Issue> = childrenByParent[issue.id].orEmpty()

    fun isLeaf(issue: Issue): Boolean = issue.id !in childrenByParent

    /** Parent, grandparent, and so on. */
    fun ancestors(issue: Issue): List<Issue> {
        if (issue.parentId == null) return emptyList()
        val result = mutableListOf<Issue>()
        val seen = hashSetOf(issue.id)
        var current = byId[issue.parentId]
        while (current != null && seen.add(current.id)) {
            result.add(current)
            current = current.parentId?.let { byId[it] }
        }
        return result
    }

    fun blockers(issue: Issue): List<Issue> = issue.blockedBy.mapNotNull { byId[it] }

    /** Issues that name [issue] as a blocker. */
    fun blocking(issue: Issue): List<Issue> = blockedByBlocker[issue.id].orEmpty()

    /** Unfinished issues that stop [issue] from being worked on: its own blockers and its ancestors'. */
    fun openBlockers(issue: Issue): List<Issue> =
        (listOf(issue) + ancestors(issue))
            .flatMap { blockers(it) }
            .filter { !it.isFinished }
            .distinctBy { it.id }

    /** A parent that holds [issue] back without an issue blocker: marked blocked, or canceled. */
    fun heldByAncestor(issue: Issue): Issue? =
        ancestors(issue).firstOrNull { it.blockedReason != null || it.status == IssueStatus.CANCELED }

    fun isReady(issue: Issue): Boolean =
        issue.status in WORKABLE &&
            isLeaf(issue) &&
            issue.blockedReason == null &&
            heldByAncestor(issue) == null &&
            openBlockers(issue).isEmpty()

    data class Urgency(val priority: Priority, val inheritedFrom: Issue? = null)

    private val urgencies: Map<IssueId, Urgency> by lazy { computeUrgencies() }

    /**
     * The priority an issue is scheduled with: its own, or that of the most urgent unfinished
     * issue waiting on it (which names it as a blocker, is its parent, or sits under a parent
     * that names it).
     */
    fun urgency(issue: Issue): Urgency = urgencies[issue.id] ?: Urgency(issue.priority)

    private fun computeUrgencies(): Map<IssueId, Urgency> {
        val result = HashMap<IssueId, Urgency>(byId.size * 2)
        byId.values.forEach { result[it.id] = Urgency(it.priority) }
        // Most urgent first, so each issue is raised at most once and ties resolve the same way every time.
        val sources = byId.values
            .filter { !it.isFinished && it.priority != Priority.NONE }
            .sortedWith(compareByDescending<Issue> { it.priority.level }.then(projectOrder))
        for (source in sources) {
            val queue = ArrayDeque(listOf(source))
            while (queue.isNotEmpty()) {
                val waiter = queue.removeFirst()
                val waitedOn = children(waiter) + blockers(waiter) + ancestors(waiter).flatMap { blockers(it) }
                for (target in waitedOn) {
                    if (!target.isFinished && result.getValue(target.id).priority.level < source.priority.level) {
                        result[target.id] = Urgency(source.priority, source)
                        queue.add(target)
                    }
                }
            }
        }
        return result
    }

    /**
     * True when [issueId] is part of a cycle, so it could never be started or finished. Every
     * issue has a start and a finish: starting waits for its blockers to finish and its parent
     * to start; finishing waits for its own start and for its children to finish. This catches
     * waiting on your own ancestor or descendant, directly or through other issues.
     */
    fun isOnCycle(issueId: IssueId): Boolean =
        listOf(Event(issueId, false), Event(issueId, true)).any { reaches(it, it) }

    private data class Event(val id: IssueId, val finish: Boolean)

    private fun waitsFor(event: Event): List<Event> {
        val issue = byId[event.id] ?: return emptyList()
        return if (event.finish) {
            listOf(Event(issue.id, false)) + children(issue).map { Event(it.id, true) }
        } else {
            blockers(issue).map { Event(it.id, true) } +
                listOfNotNull(issue.parentId?.takeIf { it in byId }?.let { Event(it, false) })
        }
    }

    private fun reaches(from: Event, target: Event): Boolean {
        val seen = hashSetOf<Event>()
        val stack = ArrayDeque(waitsFor(from))
        while (stack.isNotEmpty()) {
            val event = stack.removeLast()
            if (event == target) return true
            if (seen.add(event)) stack.addAll(waitsFor(event))
        }
        return false
    }

    companion object {
        private val WORKABLE = setOf(IssueStatus.BACKLOG, IssueStatus.TODO, IssueStatus.IN_PROGRESS)

        /** Position in the project: explicit positions first, then creation order. */
        val projectOrder: Comparator<Issue> = compareBy<Issue>(
            { it.position == null },
            { it.position ?: 0 },
            { it.number ?: Int.MAX_VALUE },
            { it.createdAt },
            { it.id.value }
        )
    }
}
