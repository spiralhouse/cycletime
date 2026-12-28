package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.sync.port.SecretStore

enum class Tracker(val label: String, val variable: String) {
    LINEAR("Linear", "LINEAR_API_KEY"), GITHUB("GitHub", "GITHUB_TOKEN");

    val id: String get() = name.lowercase()
}

/** What may be shown of a tracker key. [masked] stands for a saved key and never contains it. */
sealed interface KeyState {
    /** Empty unless a key is saved. */
    val masked: String get() = ""

    data object None : KeyState
    data class Saved(override val masked: String) : KeyState

    /** Not saved here, but the server was started with one. */
    data class FromEnvironment(val variable: String) : KeyState
}

/**
 * The keys sync uses, in its encrypted store and under its names. A team's key is only ever
 * looked up under that team's name; the server's own environment is for the local user alone.
 */
class TrackerKeys(private val secrets: SecretStore, private val env: (String) -> String? = System::getenv) {

    fun state(tracker: Tracker, owner: SharedOwner): KeyState {
        val saved = secrets.get(name(tracker, owner))
        return when {
            saved != null -> KeyState.Saved(mask(saved))
            owner is SharedOwner.Local && !env(tracker.variable).isNullOrBlank() ->
                KeyState.FromEnvironment(tracker.variable)
            else -> KeyState.None
        }
    }

    fun save(tracker: Tracker, owner: SharedOwner, key: String) = secrets.put(name(tracker, owner), key)

    fun remove(tracker: Tracker, owner: SharedOwner) = secrets.delete(name(tracker, owner))

    /** Whether [key] is exactly what is saved. An empty one stands for no key. */
    fun holds(tracker: Tracker, owner: SharedOwner, key: String): Boolean =
        secrets.get(name(tracker, owner)).orEmpty() == key

    private fun name(tracker: Tracker, owner: SharedOwner): String = when (owner) {
        SharedOwner.Local -> tracker.id
        is SharedOwner.Team -> "${tracker.id}-team-${owner.id.lowercase()}"
    }

    companion object {
        private const val MASK = "********"
        private const val SHOWN = 4
        private val LENGTH = 8..500

        /** The last characters, and only of a key long enough to spare them. */
        fun mask(key: String): String = if (key.length >= LENGTH.first * 2) MASK + key.takeLast(SHOWN) else MASK

        /** Why [key] cannot be a key, or null. */
        fun problem(key: String): String? = when {
            key.startsWith("***") -> "This is the hidden form of a key. Paste the whole key."
            key.any { it.isWhitespace() || it.code !in PRINTABLE } -> "A key has no spaces or special characters."
            key.length !in LENGTH -> "A key is ${LENGTH.first} to ${LENGTH.last} characters long."
            else -> null
        }

        private val PRINTABLE = 33..126
    }
}
