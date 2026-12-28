package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.DataRetentionService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.days

/** Purges what was deleted longer ago than its owner chose to keep it. */
class RetentionJob(private val settings: SettingsService, private val retention: DataRetentionService) {
    private val logger = LoggerFactory.getLogger(RetentionJob::class.java)

    /** One clean-up for each of the owners, each seeing only its own data. One failing does not stop the others. */
    suspend fun run(owners: suspend () -> List<SharedOwner>) {
        var all = emptyList<SharedOwner>()
        guarded("all") { all = owners() }
        for (owner in all) guarded(owner.key) { clean(owner) }
    }

    private suspend fun clean(owner: SharedOwner) = withContext(RequestContext(cleaner(owner))) {
        // Read every time, so that a changed setting counts from the next run on.
        val days = settings.retentionDays(owner)
        if (retention.expiredAfter(days) > 0) retention.purgeExpiredDeletions(days.days)
    }

    /** Nobody asked for a clean-up, so it acts as the server, for this one owner. */
    private fun cleaner(owner: SharedOwner) = when (owner) {
        SharedOwner.Local -> Principal.local
        is SharedOwner.Team -> Principal("system:retention", "Clean-up", setOf(owner.id), isLocalOwner = false)
    }

    // Not inside the loop: the native compiler cannot handle a rethrow around a suspending call there.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun guarded(whose: String, work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Clean-up of deleted items failed for $whose; trying again tomorrow", e)
        }
    }
}
