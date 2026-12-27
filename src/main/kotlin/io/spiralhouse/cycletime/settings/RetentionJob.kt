package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.application.services.DataRetentionService
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.days

/** Purges what was deleted longer ago than its owner chose to keep it. */
class RetentionJob(private val settings: SettingsService, private val retention: DataRetentionService) {
    private val logger = LoggerFactory.getLogger(RetentionJob::class.java)

    /** One clean-up for each of [owners], each seeing only its own data. One failing does not stop the others. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun run(owners: List<SharedOwner>) {
        owners.forEach { owner ->
            try {
                SettingsService.actingFor(owner) {
                    // Read every time, so that a changed setting counts from the next run on.
                    val days = settings.retentionDays(owner)
                    if (retention.expiredAfter(days) > 0) retention.purgeExpiredDeletions(days.days)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Clean-up of deleted items failed for ${owner.key}", e)
            }
        }
    }
}
