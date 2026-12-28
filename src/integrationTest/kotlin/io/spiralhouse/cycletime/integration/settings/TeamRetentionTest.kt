package io.spiralhouse.cycletime.integration.settings

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.spiralhouse.cycletime.accounts.BASE
import io.spiralhouse.cycletime.accounts.tenancy.asTeam
import io.spiralhouse.cycletime.application.commands.CreateIssueCommand
import io.spiralhouse.cycletime.application.commands.CreateProjectCommand
import io.spiralhouse.cycletime.application.services.DataRetentionService
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import io.spiralhouse.cycletime.security.logged
import io.spiralhouse.cycletime.security.securityServer
import io.spiralhouse.cycletime.security.teamDatabase
import io.spiralhouse.cycletime.settings.RetentionJob
import io.spiralhouse.cycletime.settings.SharedOwner
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Clock
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

private val AGES = listOf(0, 9, 11, 29, 31, 59, 61)
private const val LIVE = "not deleted"

/** What the clean-up that a team server runs by itself when it starts leaves of three teams' work. */
class TeamRetentionTest : StringSpec({

    "the first clean-up goes by each team's own days, or 30, and touches nothing deleted since" {
        val database = teamDatabase()
        lateinit var red: String
        lateinit var blue: String
        lateinit var green: String
        securityServer(database, cleanUpAtStart = false) {
            val ann = user("ann")
            val accounts = team.accounts
            red = accounts.createTeam(ann.id, "Red").id
            blue = accounts.createTeam(ann.id, "Blue").id
            green = accounts.createTeam(user("bob").id, "Green").id
            for (id in listOf(red, blue, green)) application.deletedWork(id)
            for ((id, days) in mapOf(red to 10, blue to 60)) {
                client.post("/api/v1/settings") {
                    header(HttpHeaders.Cookie, "ct_session=${team.credentials.startSession(ann.id)}")
                    header(HttpHeaders.Host, "localhost")
                    header(HttpHeaders.Origin, BASE)
                    setBody("""{"team":"$id","retentionDays":$days}""")
                }.status shouldBe HttpStatusCode.OK
            }
        }
        // Only now does the work become old, so that the first server had nothing to clean up
        val db = Database.connect(database, driver = "org.h2.Driver")
        makeOld(db)
        fun left() = listOf(red, blue, green).associateWith { titles(db, it) }
        left().values.toSet() shouldBe setOf((AGES.map { "$it" } + LIVE + "in a project deleted 40 days ago").toSet())

        securityServer(database) {
            eventually(10.seconds) {
                left() shouldBe mapOf(
                    red to setOf("0", "9", LIVE),
                    blue to setOf("0", "9", "11", "29", "31", "59", LIVE, "in a project deleted 40 days ago"),
                    green to setOf("0", "9", "11", "29", LIVE)
                )
            }
        }
    }

    "a team whose trial has ended keeps its deleted work, and the log says so calmly" {
        val database = teamDatabase()
        val db = Database.connect(database, driver = "org.h2.Driver")
        lateinit var red: String
        securityServer(database, cleanUpAtStart = false) {
            red = team.accounts.createTeam(user("ann").id, "Red").id
            application.deletedWork(red)
        }
        makeOld(db)
        transaction(db) { exec("UPDATE teams SET created_at = TIMESTAMP '2020-01-01 00:00:00'") }
        val before = titles(db, red)

        securityServer(database, cleanUpAtStart = false) {
            val retention: DataRetentionService by application.dependencies
            val job = RetentionJob(application.settingsService(), retention, application.sessions(), application.workspaces())
            val log = logged { job.run { listOf(SharedOwner.Team(red, "Red")) } }.filter { "RetentionJob" in it }

            log.single() shouldStartWith "INFO"
            log.single() shouldContain "Clean-up keeps the deleted items of team:$red: Read-only: the trial or subscription"
            titles(db, red) shouldBe before
        }
    }
})

private suspend fun Application.deletedWork(team: String) = asTeam(team, "test") {
    val projects: ProjectApplicationService by dependencies
    val issues: IssueApplicationService by dependencies
    val work = projects.createProject(CreateProjectCommand(name = "Work", description = null, key = "WORK"))
    val old = projects.createProject(CreateProjectCommand(name = "Old", description = null, key = "OLD"))
    suspend fun story(title: String, project: ProjectId) =
        issues.createIssue(CreateIssueCommand(title, type = IssueType.STORY, projectId = project))
    story(LIVE, work.id)
    for (age in AGES) issues.deleteIssue(story("$age", work.id).id)
    story("in a project deleted 40 days ago", old.id)
    projects.deleteProject(old.id)
}

private fun makeOld(db: Database) = transaction(db) {
    val now = Clock.System.now()
    for (age in AGES) IssuesTable.update({ IssuesTable.title eq "$age" }) { it[deletedAt] = now - age.days }
    IssuesTable.update({ IssuesTable.title eq "in a project deleted 40 days ago" }) { it[deletedAt] = now - 40.days }
    ProjectsTable.update({ ProjectsTable.name eq "Old" }) { it[deletedAt] = now - 40.days }
}

private fun titles(db: Database, team: String): Set<String> = transaction(db) {
    (IssuesTable innerJoin ProjectsTable).selectAll().where { ProjectsTable.teamId eq team }
        .mapTo(mutableSetOf()) { it[IssuesTable.title] }
}
