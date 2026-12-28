package io.spiralhouse.cycletime.application.config

import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/**
 * How long deleted items are kept when nobody chose otherwise in the settings, and whether the
 * daily clean-up runs. Read at startup from RETENTION_PERIOD and RETENTION_ENABLE_AUTO_PURGE.
 *
 * @property retentionPeriod ISO-8601 duration of 1 to [MAX_DAYS] days, such as "P30D"
 */
data class RetentionConfig(
    val retentionPeriod: String = "P30D",
    val enableAutoPurge: Boolean = true
) {
    /** The period in whole days, rounded up: nothing may go earlier than configured. */
    val days: Int get() = ceil(Duration.parse(retentionPeriod) / 1.days).toInt()

    init {
        val duration = requireNotNull(Duration.parseOrNull(retentionPeriod)) {
            "RETENTION_PERIOD must be a duration such as P30D for 30 days, not '$retentionPeriod'"
        }
        require(duration >= 1.days) {
            "Retention period must be at least 1 day to prevent accidental data loss. " +
                "Got: $retentionPeriod (${duration.inWholeDays} days)"
        }
        // Never shortened to what is possible: that would delete data earlier than asked
        require(duration <= MAX_DAYS.days) {
            "RETENTION_PERIOD must be at most $MAX_DAYS days. Got: $retentionPeriod (${duration.inWholeDays} days). " +
                "To keep deleted items for good, remove it and set RETENTION_ENABLE_AUTO_PURGE=false"
        }
    }

    companion object {
        const val MAX_DAYS = 365
    }
}
