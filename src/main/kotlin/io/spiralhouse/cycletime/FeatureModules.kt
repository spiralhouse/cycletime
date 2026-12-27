package io.spiralhouse.cycletime

import io.ktor.server.application.Application
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.settings.installSettings
import io.spiralhouse.cycletime.web.installWebAssets

/**
 * Where a feature package plugs into the running server: one line each.
 *
 * Called after dependency injection and security are set up, in both modes. A feature may add
 * routes, open public paths with `security.allowPublicPrefix`, and start background work with
 * `launch` (cancelled when the server stops) or `monitor.subscribe(ApplicationStopping)`.
 */
fun Application.installFeatures() {
    installWebAssets()
    installSettings()
}

/** What the server does for the agent bridge that only the task features know how to do. */
interface AgentSessionHooks {
    /** One line about the caller's workspace (from its request context), or null. */
    suspend fun workspaceSummary(): String?

    /** A session has ended: give up whatever it had claimed. */
    suspend fun release(clientSession: String)
}

private val HooksKey = AttributeKey<AgentSessionHooks>("cycletime.agent-session-hooks")

var Application.agentSessionHooks: AgentSessionHooks?
    get() = attributes.getOrNull(HooksKey)
    set(value) {
        if (value == null) attributes.remove(HooksKey) else attributes.put(HooksKey, value)
    }

class ManagedTeam(val id: String, val name: String)

/** What the settings feature asks the accounts feature about teams. Team mode only. */
interface TeamDirectory {
    /** The teams whose settings this user may change. */
    suspend fun manageableTeams(userId: String): List<ManagedTeam>

    /** Every team on this server, for background work only. */
    suspend fun teamIds(): List<String>
}

private val TeamDirectoryKey = AttributeKey<TeamDirectory>("cycletime.team-directory")

/** Null in local mode. In team mode, while it is null nobody may change a team's settings. */
var Application.teamDirectory: TeamDirectory?
    get() = attributes.getOrNull(TeamDirectoryKey)
    set(value) {
        if (value == null) attributes.remove(TeamDirectoryKey) else attributes.put(TeamDirectoryKey, value)
    }
