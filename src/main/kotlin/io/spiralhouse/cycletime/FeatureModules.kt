package io.spiralhouse.cycletime

import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.application.services.WorkspaceSummaryService
import io.spiralhouse.cycletime.application.services.isStartedOnDashboard
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.settings.installSettings
import io.spiralhouse.cycletime.web.installWebAssets
import kotlinx.coroutines.withContext

/**
 * Where a feature package plugs into the running server: one line each.
 *
 * Called after dependency injection and security are set up, in both modes. A feature may add
 * routes, open public paths with `security.allowPublicPrefix`, and start background work with
 * `launch` (cancelled when the server stops) or `monitor.subscribe(ApplicationStopping)`.
 */
fun Application.installFeatures() {
    agentSessionHooks = taskSessionHooks()
    installWebAssets()
    installSettings()
}

private fun Application.taskSessionHooks(): AgentSessionHooks {
    val summaries: WorkspaceSummaryService by dependencies
    val nextTasks: NextTaskService by dependencies
    val workspaces: WorkspaceService by dependencies
    val issues: ExposedIssueRepository by dependencies
    return object : AgentSessionHooks {
        override suspend fun workspaceSummary(): String? = summaries.summary()
        override suspend fun release(clientSession: String) = nextTasks.release(clientSession)
        override suspend fun interrupted(clientSession: String) = nextTasks.interrupted(clientSession)
        override suspend fun stillHere(clientSession: String) =
            withContext(RequestContext(Principal.local, clientSession = clientSession)) { workspaces.touch() }
        override suspend fun claimants(): Set<String> = issues.findOutlines()
            .filterNot { it.isStartedOnDashboard }
            .mapNotNullTo(mutableSetOf()) { it.claimedBy }
    }
}

/** What the server does for the agent bridge that only the task features know how to do. */
interface AgentSessionHooks {
    /** One line about the caller's workspace (from its request context), or null. */
    suspend fun workspaceSummary(): String?

    /** A session died or its server did: what it held is offered first, to whoever asks next. */
    suspend fun interrupted(clientSession: String)

    /** A session has ended: give up whatever it had claimed. */
    suspend fun release(clientSession: String)

    /** The session's process is still running, however long since it last asked for anything. */
    suspend fun stillHere(clientSession: String)

    /** The agent sessions that hold a claim on some task. A person on the dashboard has no process that could end. */
    suspend fun claimants(): Set<String>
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
