package io.spiralhouse.cycletime.settings

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.spiralhouse.cycletime.infrastructure.http.parseJsonBody
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject

/**
 * Settings as JSON. What GET returns can be posted back unchanged and changes nothing: keys are
 * hidden except for their last characters, and `info` is ignored. `shown` repeats what was read;
 * posted back with a change, it keeps the change from replacing a newer value.
 */
fun Route.settingsApi(scope: SettingsScope) = route("/api/v1/settings") {
    get {
        val selection = scope.select(call, call.request.queryParameters["team"])
            ?: return@get call.respondErrors(HttpStatusCode.Forbidden, NOT_YOUR_TEAM)
        call.respondSettings(scope, selection)
    }
    post {
        val request = call.settingsRequest(scope) ?: return@post
        val review = scope.settings.save(scope.userId(call), request.selection.owner, request.change)
        when {
            review.errors.isNotEmpty() -> call.respondErrors(HttpStatusCode.BadRequest, review.errors)
            review.stops(request.change) -> call.respondJson(HttpStatusCode.Conflict, review.toJson())
            else -> call.respondSettings(scope, request.selection)
        }
    }
    post("/validate") {
        val request = call.settingsRequest(scope) ?: return@post
        val review = scope.settings.review(scope.userId(call), request.selection.owner, request.change)
        call.respondJson(HttpStatusCode.OK, review.toJson())
    }
    post("/reset") {
        val request = call.settingsRequest(scope) ?: return@post
        val review = scope.settings.reset(scope.userId(call), request.selection.owner, request.change.confirmed)
        if (review.stops(request.change)) return@post call.respondJson(HttpStatusCode.Conflict, review.toJson())
        call.respondSettings(scope, request.selection)
    }
}

private class SettingsRequest(val selection: Selection, val change: SettingsChange)

private val KEY_FIELDS = Tracker.entries.associateBy { "${it.id}Key" }
private const val SHOWN = "shown"
private val SETTINGS = KEY_FIELDS.keys + setOf(SettingsService.THEME, SettingsService.RETENTION)
private val FIELDS = SETTINGS + setOf("team", "confirm", "info", SHOWN)
private val NOT_YOUR_TEAM = mapOf(SettingsService.TEAM to "You do not own this team.")

/** The request's body, or null after answering that it makes no sense. */
private suspend fun ApplicationCall.settingsRequest(scope: SettingsScope): SettingsRequest? {
    scope.refusal()?.let {
        respondErrors(HttpStatusCode.Forbidden, mapOf("sign-in" to it))
        return null
    }
    val text = receiveText().ifBlank { "{}" }
    val body = parseJsonBody(text) as? JsonObject
    val problems = when {
        body == null -> mapOf("body" to "Send a JSON object.")
        else -> (body.keys - FIELDS).associateWith { "There is no such setting." } +
            (body - "info" - SHOWN).filterValues { it !is JsonPrimitive }.mapValues { "Must be a single value." } +
            (if (body[SHOWN].isShown()) emptyMap() else mapOf(SHOWN to "Send it as you received it, or leave it out."))
    }
    if (body == null || problems.isNotEmpty()) {
        respondErrors(HttpStatusCode.BadRequest, problems)
        return null
    }
    fun value(name: String): String? = (body[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    val selection = scope.select(this, value("team"))
    if (selection == null) {
        respondErrors(HttpStatusCode.Forbidden, NOT_YOUR_TEAM)
        return null
    }
    val change = SettingsChange(
        theme = value(SettingsService.THEME),
        retentionDays = value(SettingsService.RETENTION),
        keys = KEY_FIELDS.entries.associate { (field, tracker) -> tracker to value(field) },
        shown = (body[SHOWN] as? JsonObject)?.entries?.associate { (field, was) ->
            (KEY_FIELDS[field]?.id ?: field) to (was as JsonPrimitive).contentOrNull.orEmpty()
        },
        confirmed = (body["confirm"] as? JsonPrimitive)?.booleanOrNull == true
    )
    return SettingsRequest(selection, change)
}

private fun JsonElement?.isShown(): Boolean =
    this == null || (this is JsonObject && keys.all { it in SETTINGS } && values.all { it is JsonPrimitive })

private fun Review.toJson() = buildJsonObject {
    put("valid", errors.isEmpty() && changedMeanwhile.isEmpty())
    if (errors.isNotEmpty()) put("errors", errors.toJson())
    if (changedMeanwhile.isNotEmpty()) {
        put("changed", changedMeanwhile.toJson())
        put("message", "Changed since you read it, so nothing is saved. \"changed\" has the current values.")
        return@buildJsonObject
    }
    put("wouldPurge", wouldPurge)
    if (wouldPurge > 0) {
        put("message", "$wouldPurge deleted items would be removed for good. To save this, send \"confirm\": true.")
    }
}

/** Texts by the name the caller used for the field. */
private fun Map<String, String>.toJson() = buildJsonObject {
    forEach { (field, text) ->
        put(KEY_FIELDS.entries.firstOrNull { it.value.id == field }?.key ?: field, text)
    }
}

private suspend fun ApplicationCall.respondSettings(scope: SettingsScope, selection: Selection) {
    val shared = selection.owner?.let { scope.settings.shared(it) }
    val theme = scope.settings.theme(scope.userId(this))
    val showKeys = scope.refusal() == null
    val values = buildJsonObject {
        put(SettingsService.THEME, theme.value)
        if (shared != null) {
            put(SettingsService.RETENTION, shared.retentionDays)
            // Not even the end of a key, or that there is one, for a token on a team server.
            if (showKeys) KEY_FIELDS.forEach { (field, tracker) -> put(field, (shared.keys[tracker] as? KeyState.Saved)?.masked) }
        }
    }
    respondJson(HttpStatusCode.OK, buildJsonObject {
        values.forEach { (name, value) -> put(name, value) }
        put(SHOWN, values)
        (selection.owner as? SharedOwner.Team)?.let { put("team", it.id) }
        putJsonObject("info") {
            shared?.keys?.takeIf { showKeys }?.forEach { (tracker, state) ->
                put("${tracker.id}KeySource", when (state) {
                    KeyState.None -> "none"
                    is KeyState.Saved -> "saved"
                    is KeyState.FromEnvironment -> "environment"
                })
            }
            val teams = selection.choices.filterIsInstance<SharedOwner.Team>()
            if (teams.isNotEmpty()) {
                putJsonArray("teams") { teams.forEach { addJsonObject { put("id", it.id); put("name", it.name) } } }
            }
        }
    })
}

private suspend fun ApplicationCall.respondErrors(status: HttpStatusCode, errors: Map<String, String>) =
    respondJson(status, buildJsonObject { put("errors", errors.toJson()) })

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonObject) =
    respondText(body.toString(), ContentType.Application.Json, status)
