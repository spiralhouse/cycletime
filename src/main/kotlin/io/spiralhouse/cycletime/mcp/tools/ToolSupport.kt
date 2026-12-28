package io.spiralhouse.cycletime.mcp.tools

import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.application.dto.excerpt
import io.spiralhouse.cycletime.application.services.Board
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.valueobjects.Priority
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A tool parameter and its JSON schema. */
internal class Param(val name: String, val schema: JsonObject, val required: Boolean = false)

internal fun text(name: String, description: String? = null, required: Boolean = false) =
    scalar(name, "string", description, required)

internal fun integer(name: String, description: String? = null) = scalar(name, "integer", description, false)

internal fun flag(name: String, description: String? = null) = scalar(name, "boolean", description, false)

private fun scalar(name: String, type: String, description: String?, required: Boolean) = Param(
    name,
    buildJsonObject {
        put("type", type)
        description?.let { put("description", it) }
    },
    required
)

internal fun texts(name: String, description: String? = null) = Param(
    name,
    buildJsonObject {
        put("type", "array")
        putJsonObject("items") { put("type", "string") }
        description?.let { put("description", it) }
    }
)

internal fun choice(name: String, values: List<String>, required: Boolean = false) = Param(
    name,
    buildJsonObject {
        put("type", "string")
        putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } }
    },
    required
)

internal val PRIORITIES = listOf("urgent", "high", "medium", "low", "none")
internal val STATUSES = listOf("backlog", "todo", "in_progress", "in_review", "done", "canceled")
internal val TYPES = listOf("epic", "story", "subtask")

/** The arguments of one call, with readable errors. Unknown names are refused, not ignored. */
internal class Args(private val values: JsonObject, allowed: Collection<String>, where: String) {
    init {
        val unknown = values.keys - allowed.toSet()
        require(unknown.isEmpty()) {
            "Unknown field ${unknown.joinToString(", ")} in $where. Allowed: ${allowed.joinToString(", ")}"
        }
    }

    fun has(name: String): Boolean = name in values

    /** True when the field was sent to empty the value: null or "". */
    fun clears(name: String): Boolean =
        has(name) && values[name].let { it is JsonNull || (it as? JsonPrimitive)?.content?.isBlank() == true }

    fun text(name: String): String? {
        val value = values[name] ?: return null
        if (value is JsonNull) return null
        require(value is JsonPrimitive) { "$name must be a single value" }
        return value.content.takeIf { it.isNotBlank() }
    }

    fun required(name: String): String = requireNotNull(text(name)) { "$name is required" }

    fun int(name: String): Int? = text(name)?.let {
        requireNotNull(it.toIntOrNull()) { "$name must be a whole number" }
    }

    fun flag(name: String): Boolean = text(name)?.equals("true", ignoreCase = true) == true

    /** A list of strings; a single string counts as a list of one. */
    fun list(name: String): List<String> = when (val value = values[name]) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.map {
            require(it is JsonPrimitive) { "$name must be a list of strings" }
            it.content
        }
        is JsonPrimitive -> listOfNotNull(value.content.takeIf { it.isNotBlank() })
        else -> throw IllegalArgumentException("$name must be a list of strings")
    }

    fun objects(name: String): List<JsonObject> {
        val value = requireNotNull(values[name] as? JsonArray) { "$name must be a list" }
        return value.mapIndexed { index, item ->
            requireNotNull(item as? JsonObject) { "$name[$index] must be an object" }
        }
    }

    fun priority(name: String = "priority"): Priority? = text(name)?.let { Priority.fromString(it) }
}

/**
 * Builds a tool whose arguments are checked against [params]. Every call also marks the
 * calling session as alive.
 */
internal fun tool(
    name: String,
    title: String,
    description: String,
    params: List<Param>,
    workspaces: WorkspaceService,
    hints: ToolHints = ToolHints(),
    run: suspend (Args) -> JsonObject
): Tool {
    val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { params.forEach { put(it.name, it.schema) } }
        val required = params.filter { it.required }
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it.name)) } }
    }
    val handler = ToolHandler.Async { input: JsonElement ->
        try {
            val args = Args(input as? JsonObject ?: JsonObject(emptyMap()), params.map { it.name }, name)
            params.filter { it.required }.forEach { require(args.has(it.name)) { "${it.name} is required" } }
            workspaces.touch()
            Result.success(run(args))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }
    return Tool(name, description, schema, handler, title, hints)
}

/**
 * A JSON object without the fields that are null or empty. Every text but a description is
 * forced onto one line, and titles and names are shortened: other people may have written them.
 */
internal fun compact(vararg fields: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((name, value) in fields) {
        val safe = when {
            value !is String || name == "description" -> value
            name == "title" || name == "name" -> OneLine.shown(value)
            else -> OneLine.clean(value)
        }
        val json = toJson(safe) ?: continue
        put(name, json)
    }
}

private fun toJson(value: Any?): JsonElement? = when (value) {
    null -> null
    is JsonObject -> value.takeIf { it.isNotEmpty() }
    is JsonElement -> value
    is String -> value.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) }
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Collection<*> -> value.mapNotNull { toJson(if (it is String) OneLine.clean(it) else it) }.takeIf { it.isNotEmpty() }?.let { JsonArray(it) }
    else -> JsonPrimitive(value.toString())
}

internal fun Priority.label(): String? = name.lowercase().takeIf { this != Priority.NONE }

/** One line of a list: key, title, status, priority and what still blocks it. */
internal fun brief(board: Board, issue: Issue): JsonObject {
    val blockers = if (issue.isFinished) emptyList() else board.graph.openBlockers(issue)
    return compact(
        "key" to board.key(issue),
        "title" to issue.title,
        "status" to issue.status.name.lowercase(),
        "priority" to issue.priority.label(),
        "blockedBy" to board.keys(blockers.take(MAX_BLOCKERS)),
        "blockedByTotal" to blockers.size.takeIf { it > MAX_BLOCKERS },
        "blocked" to excerpt(issue.blockedReason)
    )
}

/** issue_get_issue lists all of a task's blockers. */
private const val MAX_BLOCKERS = 10
