package io.spiralhouse.cycletime.application.services

/**
 * One line describing the project of the caller's folder, for the plugin's session-start hook.
 * It never claims a task.
 */
class WorkspaceSummaryService(
    private val workspaces: WorkspaceService,
    private val nextTasks: NextTaskService
) {
    /** Null when the folder is not linked to a project. */
    suspend fun summary(): String? {
        val project = workspaces.boundProject() ?: return null
        val result = nextTasks.next(project.id, claim = false)
        val next = result.choice?.issue
        val tail = when {
            next != null -> {
                val priority = next.priority.takeIf { it.level > 0 }?.let { " (${it.name.lowercase()})" }.orEmpty()
                "next: \"${next.title}\"$priority. Use session_get_next_task to start."
            }
            result.total == 0 -> "no tasks yet."
            result.unfinished == 0 -> "all done."
            else -> "nothing is ready to start."
        }
        val done = result.total - result.unfinished
        return "CycleTime tracks this folder: project \"${project.name}\", $done of ${result.total} done, $tail"
    }
}
