package io.spiralhouse.cycletime.settings

import io.ktor.server.application.ApplicationCall
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.teamDirectory

/** Whose shared settings a request is about. [owner] is null when that is not settled or not allowed. */
class Selection(val owner: SharedOwner?, val choices: List<SharedOwner>)

/**
 * Decides whose settings the signed-in user may see and change. What a user owns is only the outer
 * limit: a token given out for one team reaches that team alone, so the team directory's answer is
 * cut down to the teams of the caller's own sign-in.
 */
class SettingsScope(val settings: SettingsService, private val teamMode: Boolean) {

    fun userId(call: ApplicationCall): String = checkNotNull(call.signedIn) { "Settings need a sign-in" }.userId

    /**
     * Why the current call may not write, or null. In a team, what everyone shares is changed by a
     * person in a browser and never by an agent's token.
     */
    suspend fun refusal(): String? =
        NEEDS_BROWSER.takeIf { teamMode && currentRequestContext()?.browserSession != true }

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
        val allowed = call.signedIn?.teamIds.orEmpty()
        return teams.filter { it.id in allowed }.map { SharedOwner.Team(it.id, it.name) }
    }

    private companion object {
        const val NEEDS_BROWSER =
            "On a team server, settings are changed in the dashboard by a signed-in person, not with a token."
    }
}
