package io.spiralhouse.cycletime.integration.settings

import io.spiralhouse.cycletime.sync.port.SecretStore
import io.spiralhouse.cycletime.settings.TrackerKeys
import io.spiralhouse.cycletime.settings.SettingsStore
import io.spiralhouse.cycletime.domain.services.TimeProvider
import kotlin.time.Duration.Companion.days
import org.jetbrains.exposed.sql.selectAll
import io.spiralhouse.cycletime.infrastructure.database.AuditLogsTable
import io.spiralhouse.cycletime.settings.SharedOwner
import io.spiralhouse.cycletime.settings.SettingsService
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.dto.IssueDto
import io.spiralhouse.cycletime.application.dto.ProjectDto
import io.spiralhouse.cycletime.application.exceptions.ApplicationException
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.infrastructure.persistence.isDatabaseBusy
import io.spiralhouse.cycletime.integration.dashboard.dashboardServer
import io.spiralhouse.cycletime.security.securityServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.statements.StatementContext
import org.jetbrains.exposed.sql.statements.GlobalStatementInterceptor
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/** Lets a test act, once, just before a row of one table is deleted. Exposed finds it as a service. */
class BeforeDelete : GlobalStatementInterceptor {
    class Moment(val database: Database, val table: String, val act: () -> Unit)

    override fun beforeExecution(transaction: Transaction, context: StatementContext) {
        val moment = next.get() ?: return
        val now = transaction.db === moment.database && context.sql(transaction).startsWith("DELETE FROM ${moment.table} ")
        if (now && next.compareAndSet(moment, null)) moment.act()
    }

    companion object {
        val next = AtomicReference<Moment?>()
    }
}

/** A project with an epic and its story, deleted long ago, and what cleans up and restores them. */
private class LongDeleted(private val application: Application, private val caller: Principal) {
    private val issues: IssueApplicationService by application.dependencies
    private val projects: ProjectApplicationService by application.dependencies
    private val retention: DataRetentionService by application.dependencies
    private val database: Database by application.dependencies
    private val time: TimeProvider by application.dependencies
    private val secrets: SecretStore by application.dependencies
    lateinit var project: ProjectDto
    lateinit var epic: IssueDto
    lateinit var story: IssueDto

    private suspend fun <T> asCaller(block: suspend () -> T): T = withContext(RequestContext(caller)) { block() }

    suspend fun create(withProject: Boolean) = asCaller {
        project = projects.createProject(CreateProjectCommand("Shop", null, key = "SHOP"))
        epic = issues.createIssue(CreateIssueCommand("Epic", type = IssueType.EPIC, projectId = project.id))
        story = issues.createIssue(
            CreateIssueCommand("Story", type = IssueType.STORY, projectId = project.id, parentId = epic.id)
        )
        if (withProject) projects.deleteProject(project.id) else issues.deleteIssue(epic.id)
        transaction(database) {
            for (table in listOf("projects", "issues")) {
                exec("UPDATE $table SET deleted_at = TIMESTAMP '2020-01-01 00:00:00' WHERE deleted_at IS NOT NULL")
            }
        }
    }

    /** The clean-up's purge under the owner's retention lock, failing once the purge is through. */
    suspend fun purgeUnderTheLockThenFail() = asCaller {
        val owner = caller.teamIds.firstOrNull()?.let { SharedOwner.Team(it, it) } ?: SharedOwner.Local
        val settings = SettingsService(SettingsStore(database, time), TrackerKeys(secrets), retention, 30)
        shouldThrow<IllegalStateException> {
            settings.whileRetentionHolds(owner) { days ->
                retention.purgeExpiredDeletions(days.days).issues shouldBe 2
                error("the server stops here")
            }
        }
    }

    fun purgeEntries(): Long = transaction(database) { AuditLogsTable.selectAll().count() }

    fun dropIssues() = transaction(database) {
        exec("DELETE FROM issues WHERE parent_id IS NOT NULL")
        exec("DELETE FROM issues")
        Unit
    }

    suspend fun restoreIssues() = asCaller { issues.restoreIssue(epic.id); issues.restoreIssue(story.id); Unit }
    suspend fun restoreProject() = asCaller { projects.restoreProject(project.id); Unit }

    suspend fun left(): List<String> = asCaller {
        val child = issues.getIssue(story.id)?.takeIf { it.parentId == epic.id }
        listOfNotNull(projects.getProject(project.id)?.name, issues.getIssue(epic.id)?.title, child?.title)
    }

    /** Runs [purge], and [restore] elsewhere just before the purge first deletes from [table]. */
    suspend fun purging(table: String, restore: suspend () -> Unit, purge: suspend DataRetentionService.() -> Unit): Result<Unit> {
        var restored: Result<Unit>? = null
        BeforeDelete.next.set(BeforeDelete.Moment(database, table) {
            restored = CompletableFuture.supplyAsync { runCatching { runBlocking { restore() } } }.get()
        })
        // A purge by hand that starts over finds nothing deleted any more, and says so
        runCatching { asCaller { retention.purge() } }.exceptionOrNull()?.let { it.shouldBeInstanceOf<ApplicationException>() }
        return checkNotNull(restored) { "Nothing was deleted from $table" }
    }
}

private val ALL = listOf("Shop", "Epic", "Story")

/** As the product opens it: a file, its own pool and isolation level. */
private fun productDatabase(): String {
    val home = DataHome(Files.createTempDirectory("ct-purge"))
    Files.createDirectories(home.database.parent)
    return RuntimeSettings.fileDatabaseUrl(home)
}

private fun local(database: String, test: suspend LongDeleted.() -> Unit) = dashboardServer(database, cleanUpAtStart = false) {
    LongDeleted(application, Principal.local).test()
}

private fun team(database: String, test: suspend LongDeleted.() -> Unit) = securityServer(database, cleanUpAtStart = false) {
    val ann = user("ann")
    val red = team.accounts.createTeam(ann.id, "Red")
    LongDeleted(application, Principal(ann.id, "Ann", setOf(red.id), isLocalOwner = false)).test()
}

private const val YES = DataRetentionService.REQUIRED_CONFIRMATION

class PurgeAndRestoreTest : StringSpec({

    for ((mode, server) in mapOf<String, (String, suspend LongDeleted.() -> Unit) -> Unit>("local" to ::local, "team" to ::team)) {
        "$mode: issues restored after the clean-up has read them stay" {
            for (table in listOf("issue_dependencies", "issues")) server(productDatabase()) {
                create(withProject = false)
                purging(table, ::restoreIssues) { purgeExpiredDeletions() }.getOrThrow()
                left() shouldBe ALL
            }
        }

        "$mode: a project restored after the clean-up has read it stays, with its issues" {
            server(productDatabase()) {
                create(withProject = true)
                purging("issue_dependencies", ::restoreProject) { purgeExpiredDeletions() }.getOrThrow()
                left() shouldBe ALL
            }
            server(productDatabase()) {
                create(withProject = true)
                dropIssues()
                purging("projects", ::restoreProject) { purgeExpiredDeletions() }.getOrThrow()
                left() shouldBe listOf("Shop")
            }
        }

        "$mode: a clean-up that fails after purging has purged nothing and recorded nothing" {
            server(productDatabase()) {
                create(withProject = false)
                purgeUnderTheLockThenFail()
                purgeEntries() shouldBe 0
                restoreIssues()
                left() shouldBe ALL
            }
        }

        "$mode: what is restored after a purge by hand has read it stays, with its issues" {
            server(productDatabase()) {
                create(withProject = false)
                purging("issue_dependencies", ::restoreIssues) { purgeIssue(epic.id, YES, "ann") }.getOrThrow()
                left() shouldBe ALL
            }
            server(productDatabase()) {
                create(withProject = true)
                purging("issue_dependencies", ::restoreProject) { purgeProject(project.id, YES, "ann") }.getOrThrow()
                left() shouldBe ALL
            }
        }

        "$mode: a restore that comes too late is refused, not lost" {
            // The purge stands still until the restore has given up, so the wait only sets how long that takes
            server(productDatabase().replace("LOCK_TIMEOUT=5000", "LOCK_TIMEOUT=200")) {
                create(withProject = true)
                val refused = purging("issues", ::restoreProject) { purgeProject(project.id, YES, "ann") }
                refused.exceptionOrNull()!!.isDatabaseBusy() shouldBe true
                left() shouldBe emptyList()
            }
        }
    }
})
