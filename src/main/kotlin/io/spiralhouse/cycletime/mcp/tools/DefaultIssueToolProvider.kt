package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.IssueField
import io.spiralhouse.cycletime.application.commands.NewIssue
import io.spiralhouse.cycletime.application.commands.UpdateIssueCommand
import io.spiralhouse.cycletime.application.exceptions.ValidationException
import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.IssueFilter
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.valueobjects.Estimate
import io.spiralhouse.cycletime.domain.valueobjects.IssueId
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.domain.services.TaskGraph
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.JsonPrimitive

class DefaultIssueToolProvider(
    private val issueService: IssueApplicationService,
    private val nextTasks: NextTaskService,
    private val workspaces: WorkspaceService
) : ToolProvider {

    override val namespace: String = "issue"

    private val projectParam = text("project", "Default: this folder's")
    private val idParam = text("id", "Key like ACME-12, or id", required = true)
    private val forceParams = listOf(flag("force", "Override refusal"), text("reason", "Needed with force"))

    private val definitions by lazy { createTools() + changeTools() + workTools() }

    override fun getAsyncTools(): List<Tool> = definitions

    private fun createTools(): List<Tool> = listOf(
        tool(
            "create_issue",
            "New task",
            "Add one task or issue. blockedBy: keys that must finish first.",
            listOf(
                text("title", required = true),
                projectParam,
                text("description"),
                choice("type", TYPES),
                text("parent"),
                choice("priority", PRIORITIES),
                integer("estimate", "1,2,3,5,8,13"),
                text("assignee"),
                texts("labels"),
                integer("position", "Explicit order, lowest first"),
                texts("blockedBy")
            ),
            workspaces
        ) { args -> create(args) },
        tool(
            "create_issue_hierarchy",
            "Plan tasks",
            "Plan in one call: add many tasks with their order, all or nothing. " +
                "parent and blockedBy take another item's ref or an existing key. Items are in work order.",
            listOf(projectParam, itemsParam()),
            workspaces
        ) { args -> createMany(args) }
    )

    private fun changeTools(): List<Tool> = listOf(
        tool(
            "get_issue",
            "Show task",
            "Show one issue in full.",
            listOf(idParam, flag("includeDeleted"), integer("offset", "Skip in long lists")),
            workspaces,
            READ
        ) { args ->
            val id = id(args)
            val deleted = if (args.flag("includeDeleted")) {
                issueService.getIssueIncludingDeleted(id)?.takeIf { it.deletedAt != null }
            } else {
                null
            }
            deleted?.let { describeDeleted(it) } ?: describe(id, offset(args))
        },
        tool(
            "list_issues",
            "List tasks",
            "Find tasks, in project order. ready=true: only those that can start now.",
            listOf(
                projectParam,
                choice("status", STATUSES),
                choice("type", TYPES),
                choice("priority", PRIORITIES),
                text("assignee"),
                text("parent"),
                text("label"),
                text("text", "In title or description"),
                flag("ready"),
                flag("includeDeleted"),
                integer("limit", "Default 25, max 100"),
                text("cursor")
            ),
            workspaces,
            READ
        ) { args -> list(args) },
        tool(
            "update_issue",
            "Edit task",
            "Change any field. Empty string clears description, assignee, parent, estimate or position. " +
                "status todo reopens.",
            listOf(
                idParam,
                text("title"),
                text("description"),
                choice("status", STATUSES),
                choice("priority", PRIORITIES),
                integer("estimate"),
                text("assignee"),
                text("parent"),
                integer("position"),
                texts("labels", "Replaces all"),
                texts("addBlockedBy"),
                texts("removeBlockedBy")
            ) + forceParams,
            workspaces,
            ToolHints(idempotent = true)
        ) { args -> update(args) },
        tool(
            "set_priority",
            "Set priority",
            "Prioritise a task.",
            listOf(idParam, choice("priority", PRIORITIES, required = true)),
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val id = id(args)
            issueService.updateIssue(UpdateIssueCommand(id = id, priority = args.priority()))
            line(id)
        },
        tool(
            "delete_issue",
            "Delete task",
            "Delete an issue and its subtasks (restorable for 30 days).",
            listOf(idParam) + forceParams,
            workspaces,
            ToolHints(destructive = true, idempotent = true)
        ) { args ->
            issueService.deleteIssue(id(args), force = args.flag("force"), reason = args.text("reason"))
            compact("deleted" to args.required("id"))
        },
        tool(
            "restore_issue",
            "Restore task",
            "Undo deleting an issue (parent first).",
            listOf(idParam),
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val id = id(args)
            issueService.restoreIssue(id)
            line(id)
        },
        tool(
            "list_deleted_issues",
            "Deleted tasks",
            "Deleted issues.",
            listOf(projectParam, integer("offset")),
            workspaces,
            READ
        ) { args ->
            val ref = args.text("project")
            val projectId = ref?.let { workspaces.resolve(it).id }
            val board = issueService.board()
            val deleted = issueService.listDeletedIssues().issues
                .filter { projectId == null || it.projectId == projectId }
            val prefixes = issueService.prefixes()
            val shown = deleted.drop(offset(args)).take(MAX_LIMIT)
            compact(
                // An array even when empty: "none" must not look like a missing answer
                "issues" to JsonArray(shown.map { dto ->
                    val prefix = dto.projectId?.let { prefixes[it] }
                    val key = if (prefix != null && dto.number != null) "$prefix-${dto.number}" else dto.id.value
                    compact("key" to key, "title" to dto.title, "deletedAt" to dto.deletedAt?.toString())
                }),
                "total" to deleted.size.takeIf { it > shown.size },
                "live" to board.graph.byId.size.takeIf { deleted.isEmpty() }
            )
        }
    )

    private fun workTools(): List<Tool> = listOf(
        tool(
            "start_issue",
            "Start task",
            "Start working on a task (marks it in progress and yours).",
            listOf(idParam) + forceParams,
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val started = issueService.startIssue(id(args), args.flag("force"), args.text("reason"))
            compact(
                "started" to started.board.key(started.issue),
                "title" to started.issue.title,
                "takenOver" to told(started.takenOver)
            )
        },
        tool(
            "complete_issue",
            "Finish task",
            "Mark a task done. Returns what it unblocked and a preview of the next task.",
            listOf(idParam) + forceParams,
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val result = issueService.completeIssue(id(args), args.flag("force"), args.text("reason"))
            val board = result.board
            val next = result.issue.projectId?.let { describeNext(nextTasks, issueService, it, claim = false) }
            compact(
                "done" to board.key(result.issue),
                "takenOver" to told(result.takenOver),
                "parentsDone" to board.keys(result.parentsDone),
                "canceled" to board.keys(result.canceled.take(MAX_NAMED)),
                "canceledTotal" to result.canceled.size.takeIf { it > MAX_NAMED },
                "unblocked" to board.keys(result.unblocked.take(MAX_NAMED)),
                "unblockedTotal" to result.unblocked.size.takeIf { it > MAX_NAMED },
                "next" to next
            )
        },
        tool(
            "block_issue",
            "Block task",
            "Mark a task stuck: give a reason, or by = keys that must finish first.",
            listOf(idParam, text("reason"), texts("by")),
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val id = id(args)
            val (board, issue) = issueService.blockIssue(id, args.text("reason"), ids(args.list("by")))
            brief(board, issue)
        },
        tool(
            "unblock_issue",
            "Unblock task",
            "Lift a block, or with by remove those blockers.",
            listOf(idParam, texts("by")),
            workspaces,
            ToolHints(idempotent = true)
        ) { args ->
            val (board, issue) = issueService.unblockIssue(id(args), ids(args.list("by")))
            brief(board, issue)
        }
    )

    private fun told(takenOver: List<String>): String? =
        takenOver.takeIf { it.isNotEmpty() }?.joinToString("; ")

    private suspend fun id(args: Args): IssueId = issueService.resolveId(args.required("id"))

    private suspend fun ids(refs: List<String>): List<IssueId> = refs.map { issueService.resolveId(it) }

    private suspend fun line(id: IssueId): JsonObject {
        val board = issueService.board()
        return brief(board, board.graph.byId.getValue(id))
    }

    private suspend fun create(args: Args): JsonObject {
        val parentId = args.text("parent")?.let { issueService.resolveId(it) }
        val parent = parentId?.let { issueService.getIssue(it) ?: throw ValidationException("No issue '${args.text("parent")}' to be the parent: not found, or deleted") }
        val projectRef = args.text("project")
        val projectId: ProjectId = if (projectRef == null && parent?.projectId != null) {
            parent.projectId
        } else {
            workspaces.resolve(projectRef).id
        }
        if (parent?.projectId != null && parent.projectId != projectId) {
            throw ValidationException("The parent belongs to another project")
        }
        val created = issueService.createIssue(
            CreateIssueCommand(
                title = args.required("title"),
                description = args.text("description"),
                type = args.text("type")?.let { IssueType.fromString(it) } ?: issueService.childType(parent?.type),
                parentId = parentId,
                projectId = projectId,
                estimate = args.int("estimate")?.let { Estimate.of(it) },
                assigneeId = args.text("assignee"),
                priority = args.priority(),
                position = args.int("position"),
                labels = args.list("labels"),
                blockedBy = ids(args.list("blockedBy"))
            )
        )
        val board = issueService.board()
        return compact("key" to board.key(board.graph.byId.getValue(created.id)), "id" to created.id.value)
    }

    private fun itemsParam() = Param(
        "items",
        buildJsonObject {
            put("type", "array")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") { itemParams().forEach { put(it.name, it.schema) } }
                putJsonArray("required") { add(JsonPrimitive("title")) }
            }
        },
        required = true
    )

    private fun itemParams() = listOf(
        text("ref"),
        text("title"),
        text("parent"),
        texts("blockedBy"),
        choice("priority", PRIORITIES),
        text("description"),
        choice("type", TYPES),
        integer("estimate"),
        text("assignee"),
        texts("labels")
    )

    private suspend fun createMany(args: Args): JsonObject {
        val raw = args.objects("items")
        require(raw.size <= MAX_ITEMS) { "At most $MAX_ITEMS items per call" }
        val items = raw.mapIndexed { index, item -> newIssue(item, index) }
        val project = workspaces.resolve(args.text("project"))
        val (board, issues) = issueService.createIssues(project.id, items)
        return compact(
            "project" to project.key,
            "created" to items.zip(issues).map { (item, issue) ->
                compact("ref" to item.ref, "key" to board.key(issue))
            }
        )
    }

    private fun newIssue(value: JsonObject, index: Int): NewIssue {
        val item = Args(value, itemParams().map { it.name }, "items[$index]")
        return NewIssue(
            title = item.required("title"),
            ref = item.text("ref"),
            description = item.text("description"),
            type = item.text("type")?.let { IssueType.fromString(it) },
            parent = item.text("parent"),
            blockedBy = item.list("blockedBy"),
            priority = item.priority(),
            estimate = item.int("estimate")?.let { Estimate.of(it) },
            assigneeId = item.text("assignee"),
            labels = item.list("labels")
        )
    }

    private suspend fun describeDeleted(issue: IssueDto): JsonObject {
        val prefix = issue.projectId?.let { issueService.prefixes()[it] }
        return compact(
            "key" to (if (prefix != null && issue.number != null) "$prefix-${issue.number}" else null),
            "id" to issue.id.value,
            "title" to issue.title,
            "status" to issue.status.name.lowercase(),
            "description" to issue.description,
            "deletedAt" to issue.deletedAt?.toString()
        )
    }

    private fun offset(args: Args): Int = (args.int("offset") ?: 0).coerceAtLeast(0)

    /** One issue in full. Its lists of other issues start at [offset] and say how long they are. */
    private suspend fun describe(id: IssueId, offset: Int): JsonObject {
        val board = issueService.board()
        val graph = board.graph
        val issue: Issue = graph.byId[id] ?: throw ValidationException("That issue is deleted")
        val description = issueService.getIssue(id)?.description
        val blockers = graph.blockers(issue)
        val blocking = graph.blocking(issue).sortedWith(TaskGraph.projectOrder)
        val children = graph.children(issue).sortedWith(TaskGraph.projectOrder)
        fun <T> part(list: List<T>) = list.drop(offset).take(MAX_LIMIT)
        fun total(list: List<*>) = list.size.takeIf { it > part(list).size }
        val heldNote = issueService.heldElsewhere(listOf(issue))[issue.id]
        return compact(
            "key" to board.key(issue),
            "id" to issue.id.value,
            "title" to issue.title,
            "type" to issue.type.name.lowercase(),
            "status" to issue.status.name.lowercase(),
            "priority" to issue.priority.label(),
            "estimate" to issue.estimate.takeIf { it.hasValue() }?.value,
            "assignee" to issue.assigneeId,
            "labels" to issue.labels,
            "position" to issue.position,
            "parent" to graph.ancestors(issue).firstOrNull()?.let { board.key(it) },
            "description" to description,
            "blockedBy" to part(blockers).map { "${board.key(it)} ${it.status.name.lowercase()}" },
            "blockedByTotal" to total(blockers),
            "blocked" to issue.blockedReason,
            "blocks" to board.keys(part(blocking)),
            "blocksTotal" to total(blocking),
            "children" to part(children).map { brief(board, it) },
            "childrenTotal" to total(children),
            "claim" to heldNote,
            "ready" to (heldNote == null && graph.isReady(issue)).takeIf { it }
        )
    }

    private suspend fun list(args: Args): JsonObject {
        val parentId = args.text("parent")?.let { issueService.resolveId(it) }
        val project = workspaces.resolve(args.text("project"))
        val limit = (args.int("limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val page = issueService.search(
            IssueFilter(
                projectId = project.id,
                statuses = setOfNotNull(args.text("status")?.let { IssueStatus.fromString(it) }),
                type = args.text("type")?.let { IssueType.fromString(it) },
                priority = args.priority(),
                assigneeId = args.text("assignee"),
                parentId = parentId,
                label = args.text("label"),
                text = args.text("text"),
                readyOnly = args.flag("ready"),
                includeDeleted = args.flag("includeDeleted")
            ),
            limit,
            args.text("cursor")?.let { issueService.resolveId(it) }
        )
        val board: Board = page.board
        return buildJsonObject {
            put("issues", JsonArray(page.issues.map { issue ->
                if (issue.deletedAt == null) {
                    brief(board, issue)
                } else {
                    compact("key" to board.key(issue), "title" to issue.title, "deleted" to true)
                }
            }))
            if (page.total > page.issues.size) put("total", page.total)
            if (page.more) put("cursor", board.key(page.issues.last()))
        }
    }

    private suspend fun update(args: Args): JsonObject {
        val id = id(args)
        val clear = buildSet {
            if (args.clears("description")) add(IssueField.DESCRIPTION)
            if (args.clears("assignee")) add(IssueField.ASSIGNEE)
            if (args.clears("parent")) add(IssueField.PARENT)
            if (args.clears("estimate")) add(IssueField.ESTIMATE)
            if (args.clears("position")) add(IssueField.POSITION)
        }
        var takenOver = emptyList<String>()
        issueService.updateIssue(
            UpdateIssueCommand(
                id = id,
                title = args.text("title"),
                description = args.text("description"),
                estimate = args.int("estimate")?.let { Estimate.of(it) },
                assigneeId = args.text("assignee"),
                status = args.text("status")?.let { IssueStatus.fromString(it) },
                priority = args.priority(),
                parentId = args.text("parent")?.let { issueService.resolveId(it) },
                position = args.int("position"),
                labels = if (args.has("labels")) args.list("labels") else null,
                addBlockedBy = ids(args.list("addBlockedBy")),
                removeBlockedBy = ids(args.list("removeBlockedBy")),
                clear = clear,
                force = args.flag("force"),
                reason = args.text("reason")
            )
        ) { takenOver = it }
        val line = line(id)
        return told(takenOver)?.let { JsonObject(line + ("takenOver" to JsonPrimitive(it))) } ?: line
    }

    private companion object {
        val READ = ToolHints(readOnly = true, idempotent = true)
        const val DEFAULT_LIMIT = 25
        const val MAX_LIMIT = 100
        const val MAX_ITEMS = 200
        const val MAX_NAMED = 50
    }
}
