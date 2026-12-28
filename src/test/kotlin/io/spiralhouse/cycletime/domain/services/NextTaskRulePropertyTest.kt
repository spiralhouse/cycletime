package io.spiralhouse.cycletime.domain.services

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.IssueSnapshot
import io.spiralhouse.cycletime.domain.valueobjects.*
import kotlinx.datetime.Instant
import kotlin.random.Random

/** The rule against a deliberately naive restatement of it, on random graphs. */
class NextTaskRulePropertyTest : StringSpec({
    val time = MockTimeProvider(Instant.parse("2026-01-01T00:00:00Z"))
    val project = ProjectId.generate()
    val liveSessions = setOf("other")

    fun randomIssues(random: Random): List<IssueSnapshot> {
        val ids = List(random.nextInt(1, 30)) { IssueId.generate() }
        return ids.mapIndexed { index, id ->
            val status = listOf(
                IssueStatus.BACKLOG, IssueStatus.TODO, IssueStatus.TODO, IssueStatus.IN_PROGRESS,
                IssueStatus.IN_REVIEW, IssueStatus.DONE, IssueStatus.CANCELED
            ).random(random)
            val claim = if (random.nextInt(4) == 0) listOf("me", "other", "gone").random(random) else null
            IssueSnapshot(
                id = id,
                title = "t$index",
                description = null,
                type = IssueType.STORY,
                status = status,
                // Parents and blockers come from earlier issues, so there are no loops.
                parentId = if (index > 0 && random.nextInt(4) == 0) ids[random.nextInt(index)] else null,
                projectId = project,
                estimate = Estimate.none(),
                assigneeId = null,
                blockedBy = ids.take(index).filter { random.nextInt(12) == 0 },
                createdAt = time.now(),
                updatedAt = time.now(),
                priority = if (random.nextBoolean()) Priority.NONE else Priority.entries.random(random),
                number = index + 1,
                position = if (random.nextInt(5) == 0) random.nextInt(5) else null,
                blockedReason = if (random.nextInt(10) == 0) "waiting" else null,
                claimedBy = claim,
                claimedAt = claim?.let { if (random.nextInt(5) == 0) null else time.now() }
            )
        }
    }

    fun expected(all: List<IssueSnapshot>): IssueId? {
        val byId = all.associateBy { it.id }
        fun finished(i: IssueSnapshot) = i.status == IssueStatus.DONE || i.status == IssueStatus.CANCELED
        fun chain(i: IssueSnapshot) = generateSequence(i) { it.parentId?.let(byId::get) }.toList()
        fun blockers(i: IssueSnapshot) = i.blockedBy.map { byId.getValue(it) }
        fun ready(i: IssueSnapshot) =
            i.status in listOf(IssueStatus.BACKLOG, IssueStatus.TODO, IssueStatus.IN_PROGRESS) &&
                all.none { it.parentId == i.id } &&
                chain(i).none { it.blockedReason != null } &&
                chain(i).drop(1).none { it.status == IssueStatus.CANCELED } &&
                chain(i).flatMap(::blockers).all(::finished)

        val urgency = all.associate { it.id to it.priority.level }.toMutableMap()
        do {
            var changed = false
            for (waiter in all.filterNot(::finished)) {
                val waitedOn = all.filter { it.parentId == waiter.id } + chain(waiter).flatMap(::blockers)
                for (target in waitedOn.filterNot(::finished)) {
                    if (urgency.getValue(waiter.id) > urgency.getValue(target.id)) {
                        urgency[target.id] = urgency.getValue(waiter.id)
                        changed = true
                    }
                }
            }
        } while (changed)

        val live = { i: IssueSnapshot -> i.claimedAt != null && i.claimedBy in liveSessions }
        val free = all.filter { ready(it) && !(it.claimedBy != "me" && live(it)) }
        fun group(i: IssueSnapshot) = when {
            i.claimedBy == "me" && i.status == IssueStatus.IN_PROGRESS -> 0
            i.claimedBy != null && i.claimedAt == null -> 1
            i.claimedBy != null && i.claimedBy != "me" && i.status == IssueStatus.IN_PROGRESS -> 1
            else -> 2
        }
        return free.minWithOrNull(
            compareBy<IssueSnapshot>(
                { group(it) },
                { -urgency.getValue(it.id) },
                { it.position ?: Int.MAX_VALUE },
                { it.number }
            )
        )?.id
    }

    "the rule agrees with the naive model on 4,000 random graphs" {
        repeat(4000) { seed ->
            val snapshots = randomIssues(Random(seed))
            val graph = TaskGraph(snapshots.map { Issue.fromSnapshot(it, time) })

            val choice = NextTaskRule.choose(graph, project, "me") {
                !it.isInterrupted && it.claimedBy in liveSessions
            }

            withClue("seed $seed") {
                choice?.issue?.id shouldBe expected(snapshots)
                choice?.issue?.let { graph.openBlockers(it).size shouldBe 0 }
            }
        }
    }
})
