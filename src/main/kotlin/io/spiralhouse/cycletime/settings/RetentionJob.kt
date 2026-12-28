package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.accounts.tenancy.TeamReadOnlyException
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.infrastructure.database.Migration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.days

/** Until now the time of last use was not kept, so every session counts as used at this update. */
val SessionUseMigration = Migration(51, "session last use") {
    exec("UPDATE session_states SET last_activity = CURRENT_TIMESTAMP")
}

/** Purges what was deleted longer ago than its owner chose to keep it, and agent sessions long unused. */
class RetentionJob(
    private val settings: SettingsService,
    private val retention: DataRetentionService,
    private val sessions: SessionApplicationService,
    private val workspaces: WorkspaceService
) {
    private val logger = LoggerFactory.getLogger(RetentionJob::class.java)

    /** One clean-up for each of the owners, each seeing only its own data. One failing does not stop the others. */
    suspend fun run(owners: suspend () -> List<SharedOwner>) {
        var all = emptyList<SharedOwner>()
        guarded("everything") { all = owners() }
        for (owner in all) withContext(RequestContext(cleaner(owner))) {
            guarded("the deleted items of ${owner.key}") { purge(owner) }
            guarded("the unused sessions of ${owner.key}") {
                sessions.cleanupExpiredSessions(SessionApplicationService.DEFAULT_SESSION_MAX_AGE)
                workspaces.forgetSilentSessions(SessionApplicationService.DEFAULT_SESSION_MAX_AGE)
            }
        }
    }

    private suspend fun purge(owner: SharedOwner) {
        settings.whileRetentionHolds(owner) { days ->
            if (retention.expiredAfter(days) > 0) retention.purgeExpiredDeletions(days.days)
        }
    }

    /** Nobody asked for a clean-up, so it acts as the server, for this one owner. */
    private fun cleaner(owner: SharedOwner) = when (owner) {
        SharedOwner.Local -> Principal.local
        is SharedOwner.Team -> Principal("system:retention", "Clean-up", setOf(owner.id), isLocalOwner = false)
    }

    // Not inside the loop: the native compiler cannot handle a rethrow around a suspending call there.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun guarded(what: String, work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: TeamReadOnlyException) {
            logger.info("Clean-up keeps $what: ${e.message}")
        } catch (e: Exception) {
            logger.error("Clean-up failed for $what; trying again tomorrow", e)
        }
    }
}
