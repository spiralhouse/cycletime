package io.spiralhouse.cycletime

import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.server.plugins.di.dependencies
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.application.config.RetentionConfig
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.application.services.WorkspaceSummaryService
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedWorkflowRepository
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    purgeExpiredDeletionsDaily()
}

/** Removes what was deleted longer ago than the retention period, at start-up and then daily. */
private fun Application.purgeExpiredDeletionsDaily() {
    val config: RetentionConfig by dependencies
    if (!config.enableAutoPurge) return
    // The unscoped repositories: this is the server's own housekeeping, across all teams.
    val projects: ExposedProjectRepository by dependencies
    val issues: ExposedIssueRepository by dependencies
    val workflows: ExposedWorkflowRepository by dependencies
    val audit: ExposedAuditLogRepository by dependencies
    val time: TimeProvider by dependencies
    val unitOfWork: ExposedUnitOfWork by dependencies
    val retention = DataRetentionService(projects, issues, workflows, audit, time, unitOfWork, config)
    launch(Dispatchers.IO) {
        while (isActive) {
            try {
                retention.purgeExpiredDeletions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Purging expired deletions failed; trying again tomorrow", e)
            }
            delay(1.days)
        }
    }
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
        override suspend fun claimants(): Set<String> = issues.findAll().mapNotNullTo(mutableSetOf()) { it.claimedBy }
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

    /** The sessions that hold a claim on some task. */
    suspend fun claimants(): Set<String>
}

private val HooksKey = AttributeKey<AgentSessionHooks>("cycletime.agent-session-hooks")

var Application.agentSessionHooks: AgentSessionHooks?
    get() = attributes.getOrNull(HooksKey)
    set(value) {
        if (value == null) attributes.remove(HooksKey) else attributes.put(HooksKey, value)
    }
