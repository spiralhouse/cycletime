package io.spiralhouse.cycletime.settings

import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.spiralhouse.cycletime.dashboard.views.address
import io.spiralhouse.cycletime.dashboard.views.counted
import io.spiralhouse.cycletime.infrastructure.auth.security
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.web.Page
import io.spiralhouse.cycletime.web.Section
import io.spiralhouse.cycletime.web.Theme
import io.spiralhouse.cycletime.web.getPage
import io.spiralhouse.cycletime.web.notice
import io.spiralhouse.cycletime.web.postPage
import io.spiralhouse.cycletime.web.respondPage
import io.spiralhouse.cycletime.web.signedInName
import kotlinx.html.ButtonType
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.dd
import kotlinx.html.div
import kotlinx.html.dl
import kotlinx.html.dt
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.li
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.section
import kotlinx.html.select
import kotlinx.html.ul
import java.util.Locale

private const val PATH = "/dashboard/settings"

/** Begins the name of the form field that carries what the page was showing for a setting. */
private const val BASIS = "shown."

private const val NOT_SAVED = "Nothing was saved yet. See the marked setting below."

/** What the page tells the user after a change, by the name in the address. */
private val DONE = mapOf(
    "theme" to "Appearance saved.",
    "retention" to "Saved. The next daily clean-up uses the new number of days.",
    "linear" to "Linear key saved.",
    "github" to "GitHub key saved.",
    "linear-removed" to "Linear key removed.",
    "github-removed" to "GitHub key removed.",
    "backup" to "Backup taken. It is the first in the list."
)

/** The state one rendering of the page shows, including a form that could not be saved. */
private class Shown(
    val theme: Theme,
    val selection: Selection,
    val shared: SharedSettings?,
    val cleanUpRuns: Boolean,
    val change: SettingsChange = SettingsChange(),
    val review: Review = Review()
) {
    /** What is wrong with a setting that could not be saved. */
    fun problem(name: String): String? = review.errors[name]
        ?: "This was changed in the meantime. Nothing was saved, and you see the current value now."
            .takeIf { name in review.changedMeanwhile }

    /**
     * What the form for a setting says it was showing. A form that comes back for another reason
     * keeps saying what it said, so that a change since then is still noticed.
     */
    fun basis(name: String, current: String): String =
        change.shown?.get(name)?.takeIf { review.changedMeanwhile.isEmpty() } ?: current
}

fun Route.settingsPages(scope: SettingsScope, cleanUpRuns: Boolean) {
    suspend fun ApplicationCall.show(
        selection: Selection,
        change: SettingsChange = SettingsChange(),
        review: Review = Review()
    ) {
        val theme = scope.settings.theme(scope.userId(this))
        val shared = selection.owner?.let { scope.settings.shared(it) }
        val shown = Shown(theme, selection, shared, cleanUpRuns, change, review)
        val files = application.localData?.let { LocalFiles(it, it.databaseBytes(), it.backups()) }
        val teamMode = application.security.mode == RunMode.TEAM
        val done = DONE[request.queryParameters["done"]]
        val status = when {
            review.errors.isNotEmpty() -> HttpStatusCode.BadRequest
            review.stops(change) -> HttpStatusCode.Conflict
            else -> HttpStatusCode.OK
        }
        respondPage(Page("Settings", signedInName, Section.SETTINGS) {
            if (status != HttpStatusCode.OK) notice(NOT_SAVED, warn = true)
            else done?.let { notice(it) }
            appearance(shown)
            if (teamMode) teamChoice(shown)
            if (shared != null) {
                retention(shown, shared)
                keys(shown, shared)
            }
            files?.let { data(it) }
            if (!teamMode) signOut()
        }, status)
    }

    getPage(PATH) {
        if (call.refusedWithToken(scope)) return@getPage
        val selection = scope.select(call, call.request.queryParameters["team"])
        call.show(selection ?: checkNotNull(scope.select(call, null)))
    }

    settingsPost(scope, PATH) {
        val form = call.receiveParameters()
        val selection = scope.select(call, form["team"])
        if (selection == null) {
            return@settingsPost call.respondPage(Page("Not your team", call.signedInName, Section.SETTINGS) {
                p { +"Only an owner of a team can change its settings. Nothing was saved." }
            }, HttpStatusCode.Forbidden)
        }
        val change = form.settingsChange()
        val review = scope.settings.save(scope.userId(call), selection.owner, change)
        if (review.stops(change)) return@settingsPost call.show(selection, change, review)
        call.done(form.savedSection(change), (selection.owner as? SharedOwner.Team)?.id)
    }

    settingsPost(scope, "$PATH/backup") {
        val local = call.application.localData
            ?: return@settingsPost call.respondPage(Page("Not available", call.signedInName, Section.SETTINGS) {
                p { +"On a team server, backups are made by whoever runs the server." }
            }, HttpStatusCode.NotFound)
        local.backUp()
        call.done("backup", null)
    }
}

/** Every write of the settings pages goes through here. */
private fun Route.settingsPost(scope: SettingsScope, path: String, body: suspend RoutingContext.() -> Unit) =
    postPage(path) { if (!call.refusedWithToken(scope)) body() }

/** Answers a call with a token on a team server, and says whether it did. */
private suspend fun ApplicationCall.refusedWithToken(scope: SettingsScope): Boolean {
    val refusal = scope.refusal() ?: return false
    respondPage(Page("Not with a token", signedInName, Section.SETTINGS) { p { +refusal } }, HttpStatusCode.Forbidden)
    return true
}

private class LocalFiles(val data: LocalData, val databaseBytes: Long?, val backups: List<BackupFile>)

private suspend fun ApplicationCall.done(what: String, team: String?) =
    respondRedirect(address(PATH, "team" to team, "done" to what))

/** Each form on the page holds one setting. A blank key field means "leave the key alone". */
private fun Parameters.settingsChange() = SettingsChange(
    theme = this["theme"],
    retentionDays = this["retentionDays"],
    keys = Tracker.entries.associateWith { tracker ->
        if (this["remove"] == tracker.id) "" else this["${tracker.id}Key"]?.takeIf { it.isNotBlank() }
    },
    shown = names().filter { it.startsWith(BASIS) }.associate { it.removePrefix(BASIS) to this[it].orEmpty() },
    confirmed = this["confirm"] == "yes"
)

private fun Parameters.savedSection(change: SettingsChange): String {
    val key = change.keys.entries.firstOrNull { it.value != null }
    return when {
        key != null -> key.key.id + if (key.value.isNullOrEmpty()) "-removed" else ""
        change.retentionDays != null -> "retention"
        change.theme != null -> "theme"
        else -> "nothing"
    }
}

/** The form for one setting, which also sends the value it was showing. */
private fun FlowContent.settingForm(shown: Shown, name: String, current: String, content: FORM.() -> Unit) =
    form(action = PATH, method = FormMethod.post) {
        (shown.selection.owner as? SharedOwner.Team)?.let { hiddenInput(name = "team") { value = it.id } }
        hiddenInput(name = BASIS + name) { value = shown.basis(name, current) }
        content()
    }

private fun FlowContent.fieldError(name: String, message: String?) {
    if (message != null) p("field-error") { id = "$name-error"; +message }
}

private fun FlowContent.appearance(shown: Shown) = section {
    h2 { +"Appearance" }
    settingForm(shown, SettingsService.THEME, shown.theme.value) {
        fieldSet {
            legend { +"Theme" }
            div("choices") {
                listOf(Theme.SYSTEM to "Same as my system", Theme.LIGHT to "Light", Theme.DARK to "Dark")
                    .forEach { (theme, text) ->
                        label {
                            input(type = InputType.radio, name = "theme") {
                                value = theme.value
                                checked = theme == shown.theme
                            }
                            +text
                        }
                    }
            }
        }
        fieldError("theme", shown.problem(SettingsService.THEME))
        div("actions") { button(type = ButtonType.submit) { +"Save appearance" } }
    }
}

private fun FlowContent.teamChoice(shown: Shown) = section {
    val teams = shown.selection.choices.filterIsInstance<SharedOwner.Team>()
    val current = shown.selection.owner as? SharedOwner.Team
    h2 { +if (current != null) "Settings of ${current.name}" else "Team settings" }
    if (teams.isEmpty()) {
        p { +"How long deleted items are kept and which trackers are connected is up to your team's owners." }
    }
    if (teams.size > 1) {
        form(action = PATH, method = FormMethod.get, classes = "filters") {
            div {
                label { htmlFor = "team"; +"Team" }
                select {
                    id = "team"
                    name = "team"
                    teams.forEach { option { value = it.id; selected = it == current; +it.name } }
                }
            }
            button(type = ButtonType.submit, classes = "quiet") { +"Show" }
        }
    }
}

private fun FlowContent.retention(shown: Shown, shared: SharedSettings) = section {
    val error = shown.problem(SettingsService.RETENTION)
    val current = shared.retentionDays.toString()
    val purged = shown.review.wouldPurge
    h2 { +"Deleted items" }
    p {
        +"Deleted projects and issues can be restored until they are this old. Then a daily clean-up "
        +"removes them for good."
    }
    if (!shown.cleanUpRuns) {
        p("box") {
            +"The clean-up is switched off on this server (RETENTION_ENABLE_AUTO_PURGE=false), so nothing is "
            +"removed for now."
        }
    }
    settingForm(shown, SettingsService.RETENTION, current) {
        label { htmlFor = "retentionDays"; +"Days to keep deleted items" }
        input(type = InputType.text, name = "retentionDays") {
            id = "retentionDays"
            attributes["inputmode"] = "numeric"
            attributes["size"] = "4"
            attributes["aria-describedby"] = if (error == null) "retention-hint" else "retention-error retention-hint"
            if (error != null) attributes["aria-invalid"] = "true"
            value = shown.change.retentionDays?.takeIf { shown.review.changedMeanwhile.isEmpty() } ?: current
        }
        fieldError("retention", error)
        p("hint") {
            id = "retention-hint"
            +"From ${SettingsService.RETENTION_DAYS.first} to ${SettingsService.RETENTION_DAYS.last} days."
        }
        if (purged > 0) {
            div("box warn") {
                p {
                    +"${counted(purged, "deleted item")} ${if (purged == 1) "is" else "are"} already older than that "
                    +"and will be removed for good by the next clean-up. This cannot be undone."
                }
                div("actions") {
                    button(type = ButtonType.submit, name = "confirm", classes = "danger") {
                        value = "yes"
                        +"Save anyway"
                    }
                }
            }
        }
        div("actions") {
            button(type = ButtonType.submit, classes = if (purged > 0) "quiet" else null) { +"Save days" }
        }
    }
}

private fun FlowContent.keys(shown: Shown, shared: SharedSettings) = section {
    h2 { +"Tracker keys" }
    p {
        +"CycleTime uses these keys to sync issues with Linear and GitHub. They are stored encrypted, "
        +"are never shown again, and are sent only to that service."
    }
    shared.keys.forEach { (tracker, state) -> keyForm(shown, tracker, state) }
}

private fun FlowContent.keyForm(shown: Shown, tracker: Tracker, state: KeyState) {
    val field = "${tracker.id}Key"
    val error = shown.problem(tracker.id)
    settingForm(shown, tracker.id, state.masked) {
        label { htmlFor = field; +"${tracker.label} key" }
        p("hint") {
            id = "$field-hint"
            when (state) {
                KeyState.None -> +"No key saved."
                is KeyState.Saved -> {
                    +"Saved: "
                    code { +state.masked }
                    +". Paste a new key to replace it."
                }
                is KeyState.FromEnvironment ->
                    +"In use: the key in ${state.variable} from where the server was started. A key saved here wins."
            }
        }
        input(type = InputType.password, name = field) {
            id = field
            attributes["autocomplete"] = "off"
            attributes["spellcheck"] = "false"
            attributes["aria-describedby"] = if (error == null) "$field-hint" else "${tracker.id}-error $field-hint"
            if (error != null) attributes["aria-invalid"] = "true"
        }
        fieldError(tracker.id, error)
        div("actions") {
            button(type = ButtonType.submit) { +"Save ${tracker.label} key" }
            if (state is KeyState.Saved) {
                button(type = ButtonType.submit, name = "remove", classes = "danger") {
                    value = tracker.id
                    +"Remove ${tracker.label} key"
                }
            }
        }
    }
}

private fun FlowContent.data(files: LocalFiles) = section {
    h2 { +"Your data" }
    p { +"Everything is stored on this computer. To keep it elsewhere, set CYCLETIME_HOME before starting CycleTime." }
    dl("facts") {
        dt { +"Folder" }
        dd("mono path") { +files.data.folder.toString() }
        dt { +"Database" }
        dd {
            +when {
                files.data.database == null -> "Not a file: the server was started with its own DATABASE_URL"
                files.databaseBytes == null -> "Not written yet"
                else -> "${files.data.database}, ${size(files.databaseBytes)}"
            }
        }
        dt { +"Backups" }
        dd("mono path") { +files.data.backupFolder.toString() }
    }
    form(action = "$PATH/backup", method = FormMethod.post) {
        div("actions") { button(type = ButtonType.submit) { +"Back up now" } }
    }
    if (files.backups.isEmpty()) {
        p("muted") { +"No backups yet." }
        return@section
    }
    ul("rows") {
        files.backups.take(MAX_BACKUPS).forEach {
            li {
                p("mono path") { +it.path.fileName.toString() }
                p("meta") { +"${it.kind.label.replaceFirstChar { c -> c.uppercase() }}, ${size(it.bytes)}" }
            }
        }
    }
    if (files.backups.size > MAX_BACKUPS) p("hint") { +"And ${files.backups.size - MAX_BACKUPS} older ones." }
    p { +"To go back to a backup, run this in a terminal. It replaces the current data, after backing that up:" }
    pre { +"cycletime restore \"${files.backups.first().path}\" --stop" }
}

private fun FlowContent.signOut() = section {
    h2 { +"This browser" }
    form(action = "/auth/logout", method = FormMethod.post) {
        button(type = ButtonType.submit, classes = "quiet") { +"Sign out of this browser" }
    }
}

private fun size(bytes: Long): String {
    val mebibytes = bytes / BYTES_PER_UNIT / BYTES_PER_UNIT
    return if (mebibytes >= 1) String.format(Locale.ROOT, "%.1f MB", mebibytes)
    else String.format(Locale.ROOT, "%.0f KB", bytes / BYTES_PER_UNIT)
}

private const val BYTES_PER_UNIT = 1024.0
private const val MAX_BACKUPS = 10
