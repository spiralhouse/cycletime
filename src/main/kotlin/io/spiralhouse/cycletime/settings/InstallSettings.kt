package io.spiralhouse.cycletime.settings

import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.routing.routing
import io.spiralhouse.cycletime.application.config.RetentionConfig
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.security
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.sync.port.SecretStore
import io.spiralhouse.cycletime.teamDirectory
import io.spiralhouse.cycletime.web.SavedTheme
import io.spiralhouse.cycletime.web.savedTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.exposed.sql.Database
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** The settings pages and API, and the daily clean-up of deleted items that they control. */
fun Application.installSettings() {
    val database: Database by dependencies
    val time: TimeProvider by dependencies
    val retention: DataRetentionService by dependencies
    val config: RetentionConfig by dependencies
    val secrets: SecretStore by dependencies

    val settings = SettingsService(
        SettingsStore(database, time),
        TrackerKeys(secrets),
        retention,
        defaultRetentionDays = Duration.parse(config.retentionPeriod).inWholeDays.toInt()
            .coerceIn(SettingsService.RETENTION_DAYS)
    )
    savedTheme = SavedTheme { settings.theme(it.userId) }

    val teamMode = security.mode == RunMode.TEAM
    val scope = SettingsScope(settings, teamMode)
    routing {
        settingsApi(scope)
        settingsPages(scope, cleanUpRuns = config.enableAutoPurge)
    }
    if (config.enableAutoPurge) startCleanUp(RetentionJob(settings, retention), teamMode)
}

/** At the start, because a local server rarely runs for a whole day, and then daily. */
private fun Application.startCleanUp(job: RetentionJob, teamMode: Boolean) = launch {
    while (isActive) {
        val owners = if (teamMode) {
            teamDirectory?.teamIds().orEmpty().map { SharedOwner.Team(it, it) }
        } else {
            listOf(SharedOwner.Local)
        }
        job.run(owners)
        delay(CLEAN_UP_EVERY)
    }
}

private val CLEAN_UP_EVERY = 24.hours
