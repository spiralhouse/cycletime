package io.spiralhouse.cycletime.application.config

import kotlin.time.Duration.Companion.days

/**
 * How long deleted items are kept when nobody chose otherwise in the settings, and whether the
 * daily clean-up runs. Read at startup from RETENTION_PERIOD and RETENTION_ENABLE_AUTO_PURGE.
 *
 * @property retentionPeriod ISO-8601 duration of at least a day, such as "P30D"
 */
data class RetentionConfig(
    val retentionPeriod: String = "P30D",
    val enableAutoPurge: Boolean = true
) {
    init {
        val duration = kotlin.time.Duration.parse(retentionPeriod)
        require(duration >= 1.days) {
            "Retention period must be at least 1 day to prevent accidental data loss. " +
                "Got: $retentionPeriod (${duration.inWholeDays} days)"
        }
    }
}
