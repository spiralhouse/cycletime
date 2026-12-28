package io.spiralhouse.cycletime.integration.settings

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.application.config.RetentionConfig
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.domain.repositories.AuditLogRepository
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.WorkflowRepository
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.infrastructure.persistence.isDatabaseBusy
import io.spiralhouse.cycletime.integration.dashboard.DashboardServer
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.integration.dashboard.inMemoryDatabase
import io.spiralhouse.cycletime.settings.RetentionJob
import io.spiralhouse.cycletime.settings.SettingsChange
import io.spiralhouse.cycletime.settings.SettingsService
import io.spiralhouse.cycletime.settings.SettingsStore
import io.spiralhouse.cycletime.settings.SharedOwner
import io.spiralhouse.cycletime.settings.TrackerKeys
import io.spiralhouse.cycletime.sync.port.SecretStore
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.Database
import java.util.concurrent.CompletableFuture

/** Settings as the server has them, with [purging] in place of its own clean-up when given. */
internal suspend fun Application.settingsService(purging: DataRetentionService? = null): SettingsService {
    val database: Database by dependencies
    val secrets: SecretStore by dependencies
    val retention: DataRetentionService by dependencies
    return SettingsService(SettingsStore(database, SystemTimeProvider()), TrackerKeys(secrets), purging ?: retention, 30)
}

private suspend fun Application.retentionWith(clock: TimeProvider): DataRetentionService {
    val projects: ProjectRepository by dependencies
    val issues: IssueRepository by dependencies
    val workflows: WorkflowRepository by dependencies
    val audit: AuditLogRepository by dependencies
    val unitOfWork: ExposedUnitOfWork by dependencies
    return DataRetentionService(projects, issues, workflows, audit, clock, unitOfWork, RetentionConfig())
}

internal fun Application.sessions(): SessionApplicationService {
    val sessions: SessionApplicationService by dependencies
    return sessions
}

internal fun Application.workspaces(): WorkspaceService {
    val workspaces: WorkspaceService by dependencies
    return workspaces
}

private suspend fun DashboardServer.deletedTitles() = asAgent { issues.listDeletedIssues() }.issues.map { it.title }

class RetentionJobTest : StringSpec({

    "days raised while the clean-up runs either hold or are not saved" {
        dashboardServer(inMemoryDatabase() + ";LOCK_TIMEOUT=50", cleanUpAtStart = false) {
            deletedIssue(age = 40)
            val settings = application.settingsService()
            suspend fun raise() = settings.save("local", SharedOwner.Local, SettingsChange(retentionDays = "90"))

            // The clock is first asked once the days are known and before anything is purged
            var raised: Result<Unit>? = null
            val clock = object : TimeProvider {
                override fun now() = Clock.System.now().also {
                    if (raised != null) return@also
                    raised = Result.failure(IllegalStateException("still running"))
                    raised = CompletableFuture.supplyAsync {
                        runCatching { runBlocking(RequestContext(Principal.local)) { raise(); Unit } }
                    }.get()
                }
            }
            val purging = application.retentionWith(clock)
            RetentionJob(application.settingsService(purging), purging, application.sessions(), application.workspaces())
                .run { listOf(SharedOwner.Local) }

            val kept = deletedTitles().isNotEmpty()
            raised!!.isSuccess shouldBe kept
            raised!!.exceptionOrNull()?.let { it.isDatabaseBusy() shouldBe true }
            raise()
            settings.retentionDays(SharedOwner.Local) shouldBe 90
        }
    }

    "a saved number of days that makes no sense purges nothing" {
        dashboardServer(cleanUpAtStart = false) {
            deletedIssue(age = 400)
            val database: Database by application.dependencies
            val retention: DataRetentionService by application.dependencies
            val store = SettingsStore(database, SystemTimeProvider())
            val job = RetentionJob(application.settingsService(), retention, application.sessions(), application.workspaces())
            for (nonsense in listOf("", "9o", "0", "-1", "36500")) {
                store.put(SharedOwner.Local.key, SettingsService.RETENTION, nonsense)
                job.run { listOf(SharedOwner.Local) }
                deletedTitles() shouldContainExactly listOf("Deleted 400 days ago")
            }
            store.delete(SharedOwner.Local.key, SettingsService.RETENTION)
            job.run { listOf(SharedOwner.Local) }
            deletedTitles().shouldBeEmpty()
        }
    }
})
