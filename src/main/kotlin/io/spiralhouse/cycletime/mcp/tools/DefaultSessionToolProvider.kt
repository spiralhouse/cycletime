package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.NextTaskResult
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.domain.services.NextTaskRule
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.serialization.json.JsonObject

/** The one question an agent asks at the start of its work: what now? */
class DefaultSessionToolProvider(
    private val nextTasks: NextTaskService,
    private val issueService: IssueApplicationService,
    private val workspaces: WorkspaceService
) : ToolProvider {

    override val namespace: String = "session"

    private val definitions by lazy {
        listOf(
            tool(
                "get_next_task",
                "Next task",
                "What to work on now: resume or pick the next ready task and reserve it for this session.",
                listOf(text("project", "Default: this folder's")),
                workspaces,
                ToolHints(idempotent = true, alwaysLoad = true)
            ) { args ->
                val project = workspaces.resolve(args.text("project"), rebind = args.text("project") != null)
                describeNext(nextTasks, issueService, project.id)
            }
        )
    }

    override fun getAsyncTools(): List<Tool> = definitions
}

/** Claims the next task of the project and words the answer. */
internal suspend fun describeNext(
    nextTasks: NextTaskService,
    issueService: IssueApplicationService,
    projectId: ProjectId
): JsonObject {
    val result = nextTasks.next(projectId)
    val board = Board(result.graph, issueService.prefixes())
    val choice = result.choice ?: return nothingReady(board, result)
    val issue = choice.issue
    val urgency = result.graph.urgency(issue)
    val parent = result.graph.ancestors(issue).firstOrNull()
    val why = when (choice.why) {
        NextTaskRule.Why.RESUME_OWN -> "resume: you already have it in progress"
        NextTaskRule.Why.RESUME_ABANDONED -> "resume: started earlier by a session that ended or went quiet"
        NextTaskRule.Why.NEW -> {
            val inherited = urgency.inheritedFrom
            when {
                inherited != null ->
                    "${urgency.priority.name.lowercase()} because ${board.key(inherited)} is waiting for it"
                urgency.priority.label() != null -> "most urgent ready task (${urgency.priority.label()})"
                else -> "first ready task in project order"
            }
        }
    }
    return compact(
        "task" to compact(
            "key" to board.key(issue),
            "title" to issue.title,
            "status" to issue.status.name.lowercase(),
            "priority" to issue.priority.label(),
            "estimate" to issue.estimate.takeIf { it.hasValue() }?.value,
            "labels" to issue.labels,
            "parent" to parent?.let { "${board.key(it)} ${it.title}" },
            "description" to issue.description
        ),
        "why" to why,
        "ready" to choice.readyCount,
        "done" to "${result.total - result.unfinished}/${result.total}",
        "then" to "issue_start_issue, and issue_complete_issue when finished"
    )
}

private fun nothingReady(board: Board, result: NextTaskResult): JsonObject = compact(
    "message" to when {
        result.total == 0 -> "No tasks yet. Add them with issue_create_issue_hierarchy"
        result.unfinished == 0 -> "All tasks are done"
        else -> "Nothing is ready to start; see waiting"
    },
    "done" to "${result.total - result.unfinished}/${result.total}",
    "waiting" to result.waiting.take(MAX_WAITING).map {
        compact(
            "key" to board.key(it.issue),
            "title" to it.issue.title,
            "waitsFor" to board.keys(it.blockers),
            "because" to it.note
        )
    },
    "more" to (result.waiting.size - MAX_WAITING).takeIf { it > 0 }
)

private const val MAX_WAITING = 10
