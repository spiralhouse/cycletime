package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.application.context.currentRequestContext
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

/** A change to settings. Null leaves a setting alone; an empty key removes the saved one. */
data class SettingsChange(
    val theme: String? = null,
    val retentionDays: String? = null,
    val keys: Map<Tracker, String?> = emptyMap()
) {
    val isShared: Boolean get() = retentionDays != null || keys.values.any { it != null }
}

/** What saving a change would run into. [errors] names each wrong field; keys use the tracker's name. */
data class Review(val errors: Map<String, String> = emptyMap(), val wouldPurge: Int = 0)

/** The rules for what may be chosen, and where each choice is kept. */
class SettingsService(
    private val store: SettingsStore,
    private val keys: TrackerKeys,
    private val retention: DataRetentionService,
    private val defaultRetentionDays: Int
) {
    suspend fun theme(userId: String): Theme = Theme.parse(store.get("user:$userId", THEME)) ?: Theme.SYSTEM

    suspend fun retentionDays(owner: SharedOwner): Int =
        store.get(owner.key, RETENTION)?.toIntOrNull()?.takeIf { it in RETENTION_DAYS } ?: defaultRetentionDays

    suspend fun shared(owner: SharedOwner) =
        SharedSettings(retentionDays(owner), Tracker.entries.associateWith { keys.state(it, owner) })

    /** Checks [change] without saving it. */
    suspend fun review(owner: SharedOwner?, change: SettingsChange): Review {
        val errors = linkedMapOf<String, String>()
        if (change.theme != null && Theme.parse(change.theme) == null) {
            errors[THEME] = "Choose system, light or dark."
        }
        val days = change.retentionDays?.trim()?.toIntOrNull()
        if (change.retentionDays != null && days !in RETENTION_DAYS) {
            errors[RETENTION] = "Enter a whole number of days from ${RETENTION_DAYS.first} to ${RETENTION_DAYS.last}."
        }
        if (change.isShared && owner == null) errors[TEAM] = "Choose a team that you own or administer."
        change.keys.forEach { (tracker, key) ->
            val given = key?.trim().orEmpty()
            if (given.isNotEmpty() && !(owner != null && isCurrentMask(tracker, owner, given))) {
                TrackerKeys.problem(given)?.let { errors[tracker.id] = it }
            }
        }
        val shortens = owner != null && days != null && RETENTION !in errors && days < retentionDays(owner)
        return Review(errors, if (shortens) deletedBeyond(owner!!, days!!) else 0)
    }

    /** Saves a change that [review] found no errors in. */
    suspend fun save(userId: String, owner: SharedOwner?, change: SettingsChange) {
        val review = review(owner, change)
        require(review.errors.isEmpty()) { review.errors.values.joinToString(" ") }
        change.theme?.let { store.put("user:$userId", THEME, it) }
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

    /** Back to the defaults. Saved keys stay: removing one stops sync, so that is asked for by name. */
    suspend fun reset(userId: String, owner: SharedOwner?) {
        store.delete("user:$userId", THEME)
        owner?.let { store.delete(it.key, RETENTION) }
    }

    /** Whether going back to the default retention would purge deleted items, and how many. */
    suspend fun purgedByReset(owner: SharedOwner?): Int =
        if (owner == null) 0
        else review(owner, SettingsChange(retentionDays = defaultRetentionDays.toString())).wouldPurge

    private fun isCurrentMask(tracker: Tracker, owner: SharedOwner, given: String): Boolean =
        (keys.state(tracker, owner) as? KeyState.Saved)?.masked == given

    private suspend fun deletedBeyond(owner: SharedOwner, days: Int): Int =
        actingFor(owner) { retention.expiredAfter(days) }

    companion object {
        val RETENTION_DAYS = 1..365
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
