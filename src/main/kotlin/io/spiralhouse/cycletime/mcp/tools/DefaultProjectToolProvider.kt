package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.commands.UpdateProjectCommand
import io.spiralhouse.cycletime.application.dto.LIST_PAGE
import io.spiralhouse.cycletime.application.dto.ListPage
import io.spiralhouse.cycletime.application.dto.ProjectDto
import io.spiralhouse.cycletime.application.exceptions.ValidationException
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.ProjectStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class DefaultProjectToolProvider(
    private val projectService: ProjectApplicationService,
    private val issueService: IssueApplicationService,
    private val nextTasks: NextTaskService,
    private val workspaces: WorkspaceService
) : ToolProvider {

    override val namespace: String = "project"

    private val projectParam = text("project", "Key, name or id. Default: this folder's")
    private val requiredProject = text("project", required = true)

    private val definitions by lazy {
        listOf(
            tool(
                "create_project",
                "New project",
                "New project, linked to this folder. key prefixes its task keys.",
                listOf(text("name", required = true), text("description"), text("key")),
                workspaces
            ) { args ->
                val project = projectService.createProject(
                    CreateProjectCommand(args.required("name"), args.text("description"), args.text("key"))
                )
                workspaces.bind(project.id)
                compact("key" to project.key, "id" to project.id.value, "name" to project.name)
            },
            tool(
                "link_folder",
                "Link folder",
                "Link this folder to an existing project.",
                listOf(requiredProject),
                workspaces,
                ToolHints(idempotent = true)
            ) { args ->
                val project = workspaces.resolve(args.required("project"))
                if (!workspaces.bind(project.id)) {
                    throw ValidationException("This request names no folder, so there is nothing to link")
                }
                compact("linked" to (project.key ?: project.id.value), "name" to project.name)
            },
            tool(
                "get_project",
                "Project details",
                "Show one project.",
                listOf(projectParam, flag("includeDeleted")),
                workspaces,
                READ
            ) { args ->
                val ref = args.text("project")
                if (args.flag("includeDeleted") && ref != null && workspaces.find(ref) == null) {
                    summary(deletedProject(ref))
                } else {
                    describe(workspaces.resolve(ref))
                }
            },
            tool(
                "list_projects",
                "List projects",
                "All projects; deleted=true for deleted ones.",
                listOf(flag("deleted"), flag("includeDeleted"), integer("offset")),
                workspaces,
                READ
            ) { args ->
                val offset = (args.int("offset") ?: 0).coerceAtLeast(0)
                val deleted = if (args.flag("deleted") || args.flag("includeDeleted")) {
                    projectService.listDeletedProjects().projects
                } else {
                    emptyList()
                }
                // The live ones first, then the deleted ones: one list to page through
                val live = if (args.flag("deleted")) null else projectService.listProjects(ListPage(offset))
                val liveTotal = live?.totalCount ?: 0
                val shown = live?.projects.orEmpty().let { page ->
                    page + deleted.drop((offset - liveTotal).coerceAtLeast(0)).take(LIST_PAGE - page.size)
                }
                val total = liveTotal + deleted.size
                compact(
                    "projects" to JsonArray(shown.map { summary(it) }),
                    "total" to total.takeIf { it > shown.size }
                )
            },
            tool(
                "get_status",
                "Project status",
                "Summary for the start of a session: progress, in progress, blocked, what is next. Claims nothing.",
                listOf(projectParam),
                workspaces,
                READ
            ) { args -> status(workspaces.resolve(args.text("project"))) },
            tool(
                "update_project",
                "Edit project",
                "Rename, describe, archive or complete a project.",
                listOf(
                    requiredProject,
                    text("name"),
                    text("description"),
                    choice("status", listOf("active", "completed", "archived"))
                ),
                workspaces,
                ToolHints(idempotent = true)
            ) { args ->
                val project = workspaces.resolve(args.required("project"))
                val updated = projectService.updateProject(
                    UpdateProjectCommand(
                        id = project.id,
                        name = args.text("name"),
                        description = if (args.clears("description")) "" else args.text("description"),
                        status = args.text("status")?.let { ProjectStatus.fromString(it) }
                    )
                )
                summary(updated)
            },
            tool(
                "delete_project",
                "Delete project",
                "Delete a project and its issues (restorable for 30 days).",
                listOf(requiredProject),
                workspaces,
                ToolHints(destructive = true, idempotent = true)
            ) { args ->
                val ref = args.required("project")
                val project = workspaces.find(ref)
                val id = project?.id ?: deletedProject(ref).id
                projectService.deleteProject(id)
                compact("deleted" to (project?.key ?: ref))
            },
            tool(
                "restore_project",
                "Restore project",
                "Undo deleting a project, with the issues deleted along with it.",
                listOf(requiredProject),
                workspaces,
                ToolHints(idempotent = true)
            ) { args ->
                val ref = args.required("project")
                val live = workspaces.find(ref)
                val project = projectService.restoreProject(live?.id ?: deletedProject(ref).id)
                val restored = if (live != null) {
                    null
                } else {
                    issueService.board().graph.byId.values.count { it.projectId == project.id }
                }
                compact("key" to project.key, "name" to project.name, "restoredIssues" to restored)
            }
        )
    }

    override fun getAsyncTools(): List<Tool> = definitions

    private suspend fun deletedProject(ref: String): ProjectDto =
        projectService.listDeletedProjects().projects.firstOrNull {
            it.id.value == ref || it.key.equals(ref, ignoreCase = true) || it.name.equals(ref, ignoreCase = true)
        } ?: throw ValidationException("No project '$ref'")

    private fun summary(project: ProjectDto): JsonObject = compact(
        "key" to project.key,
        "id" to project.id.value.takeIf { project.key == null },
        "name" to project.name,
        "status" to project.status.name.lowercase().takeIf { project.status != ProjectStatus.ACTIVE },
        "deleted" to project.deletedAt?.toString()
    )

    private suspend fun describe(project: Project): JsonObject {
        val board = issueService.board()
        return compact(
            "key" to project.key,
            "id" to project.id.value,
            "name" to project.name,
            "description" to project.description,
            "status" to project.status.name.lowercase(),
            "issues" to board.graph.byId.values.count { it.projectId == project.id }
        )
    }

    private suspend fun status(project: Project): JsonObject {
        val result = nextTasks.next(project.id, claim = false)
        val board = issueService.board()
        val graph = board.graph
        val tasks = graph.byId.values.filter { it.projectId == project.id && graph.isLeaf(it) }
        val open = tasks.filter { !it.isFinished }
        val held = issueService.heldElsewhere(open)
        val ready = open.filter { it.id !in held && graph.isReady(it) }
        val blocked = open.filter { !graph.isReady(it) && it.status != IssueStatus.IN_REVIEW }
        val started = open.filter { it.status == IssueStatus.IN_PROGRESS }
        val stuck = open.filter { it.blockedReason != null }
        return compact(
            "project" to project.key,
            "name" to project.name,
            "done" to "${tasks.size - open.size}/${tasks.size}",
            "ready" to ready.size,
            "heldElsewhere" to held.size.takeIf { it > 0 },
            "waiting" to blocked.size,
            "inProgress" to started.take(MAX_SHOWN).map { brief(board, it) },
            "inProgressTotal" to started.size.takeIf { it > MAX_SHOWN },
            "blocked" to stuck.take(MAX_SHOWN).map { brief(board, it) },
            "blockedTotal" to stuck.size.takeIf { it > MAX_SHOWN },
            "next" to result.choice?.issue?.let { brief(board, it) }
        )
    }

    private companion object {
        val READ = ToolHints(readOnly = true, idempotent = true)
        const val MAX_SHOWN = 10
    }
}
