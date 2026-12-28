package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.NextTaskResult
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.application.services.Board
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
                val project = workspaces.resolve(args.text("project"))
                describeNext(nextTasks, issueService, project.id)
            }
        )
    }

    override fun getAsyncTools(): List<Tool> = definitions
}

/**
 * Words the next task of the project. With [claim] it is also reserved for the caller;
 * without, this is only a preview.
 */
internal suspend fun describeNext(
    nextTasks: NextTaskService,
    issueService: IssueApplicationService,
    projectId: ProjectId,
    claim: Boolean = true
): JsonObject {
    val result = nextTasks.next(projectId, claim)
    val board = Board(result.graph, issueService.prefixes())
    val choice = result.choice ?: return nothingReady(board, result)
    val issue = choice.issue
    val parent = result.graph.ancestors(issue).firstOrNull()
    return compact(
        "task" to compact(
            "key" to board.key(issue),
            "title" to issue.title,
            "status" to issue.status.name.lowercase(),
            "priority" to issue.priority.label(),
            "estimate" to issue.estimate.takeIf { it.hasValue() }?.value,
            "labels" to issue.labels,
            "parent" to parent?.let { "${board.key(it)} ${OneLine.shown(it.title)}" },
            "description" to result.description
        ),
        "why" to result.why(board),
        "ready" to choice.readyCount,
        "alsoInProgress" to alsoInProgress(board, result),
        "alsoInProgressTotal" to result.othersInProgress.size.takeIf { it > MAX_SHOWN },
        "resume" to howToResume(board, result),
        "done" to "${result.total - result.unfinished}/${result.total}",
        "then" to if (claim) {
            "issue_start_issue, and issue_complete_issue when finished"
        } else {
            "not reserved yet: issue_start_issue when you begin it"
        }
    )
}

private fun alsoInProgress(board: Board, result: NextTaskResult): List<String> =
    result.othersInProgress.take(MAX_SHOWN)
        .map { (issue, who) -> "${board.key(issue)} ${OneLine.shown(issue.title)} ($who)" }

private fun howToResume(board: Board, result: NextTaskResult): String? =
    board.keys(result.leftInOwnSessions.take(MAX_SHOWN)).takeIf { it.isNotEmpty() }?.joinToString(", ")?.let {
        "Another session of yours started $it. If that session is over, go on with it: issue_start_issue"
    }

private fun nothingReady(board: Board, result: NextTaskResult): JsonObject = compact(
    "message" to when {
        result.total == 0 -> "No tasks yet. Add them with issue_create_issue_hierarchy"
        result.unfinished == 0 -> "All tasks are done"
        else -> "Nothing is ready to start; see waiting"
    },
    "done" to "${result.total - result.unfinished}/${result.total}",
    "alsoInProgress" to alsoInProgress(board, result),
    "alsoInProgressTotal" to result.othersInProgress.size.takeIf { it > MAX_SHOWN },
    "resume" to howToResume(board, result),
    "waiting" to result.waiting.take(MAX_SHOWN).map {
        compact(
            "key" to board.key(it.issue),
            "title" to it.issue.title,
            "waitsFor" to board.keys(it.blockers.take(MAX_SHOWN)),
            "waitsForTotal" to it.blockers.size.takeIf { size -> size > MAX_SHOWN },
            "because" to it.note
        )
    },
    "more" to (result.waiting.size - MAX_SHOWN).takeIf { it > 0 }
)

private const val MAX_SHOWN = 10
