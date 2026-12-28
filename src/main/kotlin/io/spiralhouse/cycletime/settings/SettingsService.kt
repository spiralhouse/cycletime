package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.application.config.RetentionConfig
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.web.Theme
import kotlinx.coroutines.withContext

/** Whom the shared settings belong to: the one local user, or a team. */
sealed interface SharedOwner {
    val key: String

    data object Local : SharedOwner {
        override val key = "local"
    }

    data class Team(val id: String, val name: String) : SharedOwner {
        override val key get() = "team:$id"
    }
}

data class SharedSettings(val retentionDays: Int, val keys: Map<Tracker, KeyState>)

/**
 * A change to settings. Null leaves a setting alone; an empty key removes the saved one.
 *
 * @property shown what whoever sends this was looking at, by the name of the setting, or null when
 *   it was not based on anything read before
 * @property confirmed whether purging deleted items by this was agreed to
 */
data class SettingsChange(
    val theme: String? = null,
    val retentionDays: String? = null,
    val keys: Map<Tracker, String?> = emptyMap(),
    val shown: Map<String, String>? = null,
    val confirmed: Boolean = false
) {
    val isShared: Boolean get() = retentionDays != null || keys.values.any { it != null }
}

/**
 * What saving a change would run into. [errors] names each wrong field; keys use the tracker's name.
 * [changedMeanwhile] has the current value of each setting that is no longer what the sender was shown.
 */
data class Review(
    val errors: Map<String, String> = emptyMap(),
    val wouldPurge: Int = 0,
    val changedMeanwhile: Map<String, String> = emptyMap()
) {
    fun stops(change: SettingsChange): Boolean =
        errors.isNotEmpty() || changedMeanwhile.isNotEmpty() || (wouldPurge > 0 && !change.confirmed)
}

/** The rules for what may be chosen, and where each choice is kept. */
class SettingsService(
    private val store: SettingsStore,
    private val keys: TrackerKeys,
    private val retention: DataRetentionService,
    private val defaultRetentionDays: Int
) {
    suspend fun theme(userId: String): Theme = Theme.parse(store.get(personal(userId), THEME)) ?: Theme.SYSTEM

    suspend fun retentionDays(owner: SharedOwner): Int =
        parsedDays(store.get(owner.key, RETENTION)) ?: defaultRetentionDays

    /**
     * Runs [purge] with the days [owner] chose. They cannot change until it is done, and what it
     * purged is only gone if they held to the end. Without a clear number nothing runs.
     */
    suspend fun <T> whileRetentionHolds(owner: SharedOwner, purge: suspend (days: Int) -> T): T =
        store.alone(listOf(owner.key)) {
            val saved = store.get(owner.key, RETENTION)
            purge(if (saved == null) defaultRetentionDays else checkNotNull(parsedDays(saved)) { "Unclear retention" })
        }

    suspend fun shared(owner: SharedOwner) =
        SharedSettings(retentionDays(owner), Tracker.entries.associateWith { keys.state(it, owner) })

    /** Checks [change] without saving it. */
    suspend fun review(userId: String, owner: SharedOwner?, change: SettingsChange): Review {
        val changed = changedMeanwhile(userId, owner, change)
        if (changed.isNotEmpty()) return Review(changedMeanwhile = changed)
        val errors = linkedMapOf<String, String>()
        if (change.theme != null && Theme.parse(change.theme) == null) {
            errors[THEME] = "Choose system, light or dark."
        }
        val days = change.retentionDays?.trim()?.toIntOrNull()
        if (change.retentionDays != null && days !in RETENTION_DAYS) {
            errors[RETENTION] = "Enter a whole number of days from ${RETENTION_DAYS.first} to ${RETENTION_DAYS.last}."
        }
        if (change.isShared && owner == null) errors[TEAM] = "Choose a team that you own."
        change.keys.forEach { (tracker, key) ->
            val given = key?.trim().orEmpty()
            if (given.isNotEmpty() && !(owner != null && isCurrentMask(tracker, owner, given))) {
                TrackerKeys.problem(given)?.let { errors[tracker.id] = it }
            }
        }
        val valid = owner != null && days != null && RETENTION !in errors
        return Review(errors, if (valid) purgedBy(owner!!, days!!) else 0)
    }

    /** The settings in [change] that are neither what its sender was shown nor what is asked for. */
    private suspend fun changedMeanwhile(userId: String, owner: SharedOwner?, change: SettingsChange) = buildMap {
        val shown = change.shown ?: return@buildMap
        val saved = this@SettingsService.keys
        fun compare(name: String, current: String, wanted: (String) -> Boolean) {
            if (shown[name] != current && !wanted(current)) put(name, current)
        }
        change.theme?.let { theme -> compare(THEME, theme(userId).value) { it == theme } }
        if (owner == null) return@buildMap
        change.retentionDays?.let { days -> compare(RETENTION, retentionDays(owner).toString()) { it == days.trim() } }
        change.keys.forEach { (tracker, key) ->
            val given = key?.trim() ?: return@forEach
            compare(tracker.id, saved.state(tracker, owner).masked) { it == given || saved.holds(tracker, owner, given) }
        }
    }

    /** Saves [change] unless something stops it, and tells what [review] found. All or nothing. */
    suspend fun save(userId: String, owner: SharedOwner?, change: SettingsChange): Review =
        store.alone(listOfNotNull(personal(userId), owner?.key?.takeIf { change.isShared })) {
            review(userId, owner, change).also { if (!it.stops(change)) write(userId, owner, change) }
        }

    private suspend fun write(userId: String, owner: SharedOwner?, change: SettingsChange) {
        change.theme?.let { store.put(personal(userId), THEME, it) }
        if (owner == null) return
        change.retentionDays?.let { store.put(owner.key, RETENTION, it.trim().toInt().toString()) }
        change.keys.forEach { (tracker, key) ->
            val given = key?.trim() ?: return@forEach
            when {
                given.isEmpty() -> keys.remove(tracker, owner)
                !isCurrentMask(tracker, owner, given) -> keys.save(tracker, owner, given)
            }
        }
    }

    /**
     * Back to the defaults, unless that would purge deleted items and was not [confirmed]. Saved keys
     * stay: removing one stops sync, so that is asked for by name.
     */
    suspend fun reset(userId: String, owner: SharedOwner?, confirmed: Boolean): Review =
        store.alone(listOfNotNull(personal(userId), owner?.key)) {
            val purged = if (owner == null) 0 else purgedBy(owner, defaultRetentionDays)
            if (purged == 0 || confirmed) {
                store.delete(personal(userId), THEME)
                owner?.let { store.delete(it.key, RETENTION) }
            }
            Review(wouldPurge = purged)
        }

    private fun personal(userId: String) = "user:$userId"

    private fun parsedDays(saved: String?): Int? = saved?.toIntOrNull()?.takeIf { it in RETENTION_DAYS }

    private fun isCurrentMask(tracker: Tracker, owner: SharedOwner, given: String): Boolean =
        given.isNotEmpty() && keys.state(tracker, owner).masked == given

    /** How many deleted items go when [owner] keeps them for only [days] from now on. */
    private suspend fun purgedBy(owner: SharedOwner, days: Int): Int =
        if (days >= retentionDays(owner)) 0 else actingFor(owner) { retention.expiredAfter(days) }

    companion object {
        val RETENTION_DAYS = 1..RetentionConfig.MAX_DAYS
        const val THEME = "theme"
        const val RETENTION = "retentionDays"
        const val TEAM = "team"

        /**
         * Runs [block] as the caller, limited to [owner]. It only ever narrows: a caller who does not
         * already have [owner] is refused, whoever asked.
         */
        suspend fun <T> actingFor(owner: SharedOwner, block: suspend () -> T): T {
            val current = checkNotNull(currentRequestContext()) { "Settings need a caller" }
            val caller = current.principal
            return when (owner) {
                SharedOwner.Local -> {
                    check(caller.isLocalOwner) { "The local settings are for the local user" }
                    block()
                }
                is SharedOwner.Team -> {
                    check(owner.id in caller.teamIds) { "The caller has no access to this team" }
                    withContext(current.copy(principal = caller.copy(teamIds = setOf(owner.id)))) { block() }
                }
            }
        }
    }
}
