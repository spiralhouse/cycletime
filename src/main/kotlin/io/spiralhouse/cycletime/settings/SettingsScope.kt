package io.spiralhouse.cycletime.settings

import io.ktor.server.application.ApplicationCall
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.teamDirectory

/** Whose shared settings a request is about. [owner] is null when that is not settled or not allowed. */
class Selection(val owner: SharedOwner?, val choices: List<SharedOwner>)

/** Decides whose settings the signed-in user may see and change. */
class SettingsScope(val settings: SettingsService, private val teamMode: Boolean) {

    fun userId(call: ApplicationCall): String = checkNotNull(call.signedIn) { "Settings need a sign-in" }.userId

    /** Null when [team] is named but is not one this user may manage. */
    suspend fun select(call: ApplicationCall, team: String?): Selection? {
        val choices = choices(call)
        if (team.isNullOrBlank() || !teamMode) return Selection(choices.singleOrNull(), choices)
        val chosen = choices.filterIsInstance<SharedOwner.Team>().firstOrNull { it.id == team } ?: return null
        return Selection(chosen, choices)
    }

    private suspend fun choices(call: ApplicationCall): List<SharedOwner> {
        if (!teamMode) return listOf(SharedOwner.Local)
        val teams = call.application.teamDirectory?.manageableTeams(userId(call)).orEmpty()
        return teams.map { SharedOwner.Team(it.id, it.name) }
    }
}
