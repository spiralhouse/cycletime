package io.spiralhouse.cycletime.accounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldBeEmpty as shouldBeEmptyMap
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.accounts.tenancy.TeamReadOnlyException
import io.spiralhouse.cycletime.accounts.tenancy.Tenancy
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedAgentStateRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedAuditLogRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedIssueRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedProjectRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedSessionRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedWorkflowRepository
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.domain.repositories.Takeover
import io.spiralhouse.cycletime.domain.repositories.IssueQuery
import io.spiralhouse.cycletime.domain.entities.AuditLog
import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.entities.Session
import io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ProjectNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.SessionNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.repositories.SessionHolder
import io.spiralhouse.cycletime.domain.valueobjects.IssueStatus
import io.spiralhouse.cycletime.domain.valueobjects.IssueType
import io.spiralhouse.cycletime.domain.valueobjects.ProjectStatus
import io.spiralhouse.cycletime.domain.valueobjects.WorkflowId
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAgentStateRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedSessionRepository
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/** Two teams in one database. What one stored, the other cannot see, change or remove. */
class TenantRepositoriesTest : StringSpec({
    lateinit var fixture: TeamFixture

    /** One team, with what it stored through the scoped repositories. */
    class Side(val user: User, val team: Team, val tenancy: Tenancy) {
        val time = fixture.time
        val db = fixture.database
        val projects = TenantScopedProjectRepository(ExposedProjectRepository(time, db), tenancy)
        val issues = TenantScopedIssueRepository(ExposedIssueRepository(time, db), tenancy)
        val sessions = TenantScopedSessionRepository(ExposedSessionRepository(time, db), tenancy)
        val state = TenantScopedAgentStateRepository(ExposedAgentStateRepository(time, db), tenancy)
        val audit = TenantScopedAuditLogRepository(ExposedAuditLogRepository(time, db), tenancy)
        val project = Project.create("Plan", "of ${team.name}", time, user.login.uppercase())
        val story = Issue.create("Story", null, IssueType.STORY, projectId = project.id, timeProvider = time)
        val sub = Issue.create(
            "Step", null, IssueType.SUBTASK, parentId = story.id, projectId = project.id, timeProvider = time
        )

        suspend fun <T> acting(block: suspend Side.() -> T): T =
            withContext(RequestContext(Principal(user.id, user.login, setOf(team.id), isLocalOwner = false))) {
                block()
            }

        suspend fun store() = acting {
            story.updateAssignee("same-name")
            projects.save(project)
            issues.save(story)
            issues.save(sub)
        }
    }

    suspend fun side(login: String, tenancy: Tenancy = Tenancy(fixture.database)): Side {
        val user = fixture.user(login)
        return Side(user, fixture.server.accounts.createTeam(user.id, "$login team"), tenancy)
    }

    lateinit var a: Side
    lateinit var b: Side

    beforeEach {
        fixture = TeamFixture()
        a = side("ada")
        b = side("bob")
        a.store()
        b.store()
    }
    afterEach { fixture.close() }

    "every list holds the caller's own rows only" {
        a.acting {
            projects.findAll().map { it.id } shouldBe listOf(project.id)
            projects.findByStatus(ProjectStatus.ACTIVE).map { it.id } shouldBe listOf(project.id)
            issues.findAll().map { it.id } shouldContainExactlyInAnyOrder listOf(story.id, sub.id)
            issues.findByAssignee("same-name").map { it.id } shouldBe listOf(story.id)
            issues.findByType(IssueType.SUBTASK).map { it.id } shouldBe listOf(sub.id)
            issues.findByStatus(IssueStatus.BACKLOG).map { it.id } shouldContainExactlyInAnyOrder
                listOf(story.id, sub.id)
            issues.findByParent(b.story.id).shouldBeEmpty()
            issues.findByProject(b.project.id).shouldBeEmpty()
            issues.findByNumber(b.project.id, 1).shouldBeNull()
            issues.findById(b.story.id).shouldBeNull()
            issues.exists(b.story.id) shouldBe false
            projects.exists(b.project.id) shouldBe false
            projects.findById(b.project.id).shouldBeNull()
            projects.findByKey(project.key!!)!!.id shouldBe project.id
            projects.findByKey(b.project.key!!).shouldBeNull()
        }
    }

    "pages, outlines, counts and searches hold the caller's own rows only" {
        a.acting {
            val both = listOf(project.id, b.project.id)
            issues.findOutlines().map { it.id } shouldContainExactlyInAnyOrder listOf(story.id, sub.id)
            issues.findByIds(listOf(story.id, b.story.id)).map { it.id } shouldBe listOf(story.id)
            issues.page(IssueQuery(projectId = null)).total shouldBe 2
            issues.page(IssueQuery(b.project.id)).total shouldBe 0
            issues.page(IssueQuery(projectId = null, parentId = b.story.id)).total shouldBe 0
            issues.page(IssueQuery(projectId = null, among = setOf(b.project.id))).total shouldBe 0
            issues.issueCounts(both) shouldBe mapOf(project.id to 2, b.project.id to 0)
            issues.taskCounts(both)[b.project.id] shouldBe emptyMap()
            issues.labels(b.project.id).shouldBeEmpty()
            issues.descriptionsContaining(b.project.id, "").shouldBeEmpty()
            projects.keys().keys shouldBe setOf(project.id)
            projects.page(null, 0, 10).items.map { it.id } shouldBe listOf(project.id)
            projects.page(null, 0, 10, setOf(b.project.id)).total shouldBe 0
            issues.softDelete(story.id)
            issues.findDeletedOutlines().map { it.id } shouldContainExactlyInAnyOrder listOf(story.id, sub.id)
        }
        b.acting { issues.findDeletedOutlines().shouldBeEmpty() }
    }

    "another team's rows cannot be deleted, restored or removed for good" {
        a.acting {
            shouldThrow<IssueNotFoundException> { issues.softDelete(b.sub.id) }
            shouldThrow<IssueNotFoundException> { issues.delete(b.sub.id) }
            shouldThrow<IssueNotFoundException> { issues.purge(b.sub.id) }
            shouldThrow<ProjectNotFoundException> { projects.softDelete(b.project.id) }
            shouldThrow<ProjectNotFoundException> { projects.delete(b.project.id) }
            shouldThrow<ProjectNotFoundException> { projects.purge(b.project.id) }
        }
        b.acting {
            issues.softDelete(sub.id)
        }
        a.acting {
            shouldThrow<IssueNotFoundException> { issues.restore(b.sub.id) }
            issues.findDeleted().shouldBeEmpty()
            issues.findIncludingDeleted(b.sub.id).shouldBeNull()
            projects.findIncludingDeleted(b.project.id).shouldBeNull()
        }
        b.acting {
            issues.findDeleted().map { it.id } shouldBe listOf(sub.id)
            issues.restore(sub.id)
            issues.findById(sub.id).shouldNotBeNull()
            projects.softDelete(project.id)
        }
        a.acting { shouldThrow<ProjectNotFoundException> { projects.restore(b.project.id) } }
        b.acting {
            projects.restore(project.id)
            projects.findById(project.id).shouldNotBeNull()
        }
    }

    "the clean-up of one team removes its own old deletions, children first, and no one else's" {
        listOf(a, b).forEach { it.acting { issues.softDelete(story.id); projects.softDelete(project.id) } }
        fixture.time.advance(40.days)
        val cutoff = fixture.time.now() - 30.days

        a.acting {
            projects.findDeletedBefore(cutoff).map { it.id } shouldBe listOf(project.id)
            shouldThrow<ValidationException> { projects.purgeDeletedBefore(cutoff) }
            issues.purgeDeletedBefore(cutoff) shouldBe 2
            projects.purgeDeletedBefore(cutoff) shouldBe 1
            projects.findDeleted().shouldBeEmpty()
        }
        b.acting {
            issues.findDeletedBefore(cutoff).map { it.id } shouldContainExactlyInAnyOrder listOf(story.id, sub.id)
            projects.findDeleted().map { it.id } shouldBe listOf(project.id)
        }
    }

    "a caller with no team, or no caller at all, sees nothing and can write nothing" {
        val project = Project.create("Orphan", null, fixture.time)

        a.issues.findAll().shouldBeEmpty()
        a.projects.findAll().shouldBeEmpty()
        shouldThrow<ValidationException> { a.projects.save(project) }
        shouldThrow<ProjectNotFoundException> { a.issues.save(a.story) }
    }

    "a project cannot take another team's issues with it, and a task needs a project" {
        a.acting {
            project.addIssue(b.story.id)
            shouldThrow<IssueNotFoundException> { projects.save(project) }
            shouldThrow<ValidationException> {
                issues.save(Issue.create("Loose", null, IssueType.STORY, timeProvider = fixture.time))
            }
        }
    }

    "a team that has not paid can read but not change" {
        val unpaid = Tenancy(fixture.database) { "The trial is over" }
        val readOnly = Side(a.user, a.team, unpaid)

        readOnly.acting {
            issues.findByProject(a.project.id).size shouldBe 2
            shouldThrow<TeamReadOnlyException> { issues.save(a.story) }
            shouldThrow<TeamReadOnlyException> { issues.softDelete(a.sub.id) }
            shouldThrow<TeamReadOnlyException> { projects.softDelete(a.project.id) }
            shouldThrow<TeamReadOnlyException> { projects.save(Project.create("More", null, fixture.time)) }
        }
        a.acting { issues.findByProject(project.id).size shouldBe 2 }
    }

    "the audit log shows a team the entries about its own projects and issues only" {
        val plain = ExposedAuditLogRepository(fixture.time, fixture.database)
        fun entry(type: String, id: String) = AuditLog.manualPurge(type, id, "someone", fixture.time.now())
        val mine = listOf(entry("project", a.project.id.value), entry("issue", a.story.id.value))
        val theirs = listOf(entry("project", b.project.id.value), entry("issue", b.story.id.value))
        val server = AuditLog.scheduledPurge(1, 2, 0, fixture.time.now(), fixture.time.now())
        (mine + theirs + server).forEach { plain.create(it) }

        a.acting {
            audit.findAll(100).map { it.id } shouldContainExactlyInAnyOrder mine.map { it.id }
            audit.findById(mine.first().id)!!.purgedBy shouldBe "manual:someone"
            theirs.forEach { audit.findById(it.id).shouldBeNull() }
            audit.findById(server.id).shouldBeNull()
            audit.findByEntityId(b.project.id.value).shouldBeEmpty()
            audit.findByEntityId("system").shouldBeEmpty()
            audit.findByEntityId(a.story.id.value).map { it.id } shouldBe listOf(mine[1].id)
        }
        a.audit.findAll(100).shouldBeEmpty()
    }

    "another team's newer audit entries do not push a team's own out of a limited list" {
        val plain = ExposedAuditLogRepository(fixture.time, fixture.database)
        fun entry(side: Side) = AuditLog.manualPurge("project", side.project.id.value, "someone", fixture.time.now())
        val older = entry(a).also { plain.create(it) }
        fixture.time.advance(1.minutes)
        val newer = entry(a).also { plain.create(it) }
        fixture.time.advance(1.minutes)
        repeat(3) { plain.create(entry(b)) }

        a.acting {
            audit.findAll(2).map { it.id } shouldBe listOf(newer.id, older.id)
            audit.findAll(1).map { it.id } shouldBe listOf(newer.id)
        }
    }

    "sessions belong to the team that opened them" {
        val mine = Session.create(a.project.id, fixture.time)
        val theirs = Session.create(b.project.id, fixture.time)
        a.acting { sessions.save(mine) }
        b.acting { sessions.save(theirs) }
        val since = fixture.time.now() - 1.minutes

        a.acting {
            sessions.findAll().map { it.sessionKey } shouldBe listOf(mine.sessionKey)
            sessions.findRecentSessions(since).map { it.sessionKey } shouldBe listOf(mine.sessionKey)
            sessions.findByProject(b.project.id).shouldBeEmpty()
            sessions.findByKey(theirs.sessionKey).shouldBeNull()
            sessions.exists(theirs.sessionKey) shouldBe false
            sessions.count() shouldBe 1
            shouldThrow<SessionNotFoundException> { sessions.save(theirs) }
            shouldThrow<ProjectNotFoundException> { sessions.save(Session.create(b.project.id, fixture.time)) }
            sessions.delete(theirs.sessionKey)
        }
        b.acting { sessions.count() shouldBe 1 }

        fixture.time.advance(2.days)
        val before = fixture.time.now() - 1.days
        a.acting {
            sessions.findExpiredSessions(before).map { it.sessionKey } shouldBe listOf(mine.sessionKey)
            sessions.deleteExpiredSessions(before) shouldBe 1
        }
        // The server's own clean-up has no caller, and takes whatever has expired.
        a.sessions.findExpiredSessions(before).map { it.sessionKey } shouldBe listOf(theirs.sessionKey)
        a.sessions.deleteExpiredSessions(before) shouldBe 1
        b.acting { sessions.count() shouldBe 0 }
    }

    "folders are linked per person, and session activity is seen by the team only" {
        val now = fixture.time.now()
        a.acting {
            state.bindWorkspace("/work/same", project.id, now)
            state.recordActivity("agent", now)
            shouldThrow<ProjectNotFoundException> { state.bindWorkspace("/work/other", b.project.id, now) }
        }
        shouldThrow<ProjectNotFoundException> { a.state.bindWorkspace("/work/x", a.project.id, now) }

        a.acting {
            state.projectForWorkspace("/work/same") shouldBe project.id
            state.lastActivity(listOf("agent")).keys shouldBe setOf("agent")
        }
        b.acting {
            state.projectForWorkspace("/work/same").shouldBeNull()
            state.lastActivity(listOf("agent")).shouldBeEmptyMap()
        }
    }

    "a team server has no custom workflows to show or to change" {
        val workflows = TenantScopedWorkflowRepository()
        val id = WorkflowId.generate()

        workflows.findAll().shouldBeEmpty()
        workflows.findDeleted().shouldBeEmpty()
        workflows.findDeletedBefore(fixture.time.now()).shouldBeEmpty()
        workflows.findById(id).shouldBeNull()
        workflows.findIncludingDeleted(id).shouldBeNull()
        workflows.existsById(id) shouldBe false
        workflows.delete(id) shouldBe false
        workflows.purgeDeletedBefore(fixture.time.now()) shouldBe 0
        shouldThrow<ValidationException> { workflows.softDelete(id) }
        shouldThrow<ValidationException> { workflows.restore(id) }
        shouldThrow<ValidationException> { workflows.purge(id) }
    }

    "what is noted about a takeover goes with the team's own forgotten sessions only" {
        val (kept, gone) = "${a.user.id}|~kept" to "${a.user.id}|~gone"
        val note = Takeover("Claude Code", fixture.time.now())
        a.acting {
            state.recordActivity(kept, time.now() + 2.days)
            state.recordActivity(gone, time.now())
            state.recordTakeover(story.id, kept, note)
            state.recordTakeover(story.id, gone, note)
        }
        b.acting { state.recordTakeover(story.id, "${b.user.id}|~unrecorded", note) }

        a.acting { state.forgetSilent(time.now() + 1.days) } shouldBe 1

        a.acting {
            state.takeover(story.id, kept) shouldBe note
            state.takeover(story.id, gone) shouldBe null
        }
        b.acting { state.takeover(story.id, "${b.user.id}|~unrecorded") } shouldBe note
    }

    "the holder of a session is named to a teammate only" {
        val session = "${b.user.id}|1"
        b.acting { state.recordActivity(session, time.now(), "Claude Code") }
        a.acting { state.holders(listOf(session)) } shouldBe emptyMap()
        b.acting { state.holders(listOf(session, "dashboard:${b.user.id}", "${a.user.id}|1", "anonymous")) } shouldBe mapOf(
            session to SessionHolder("bob", "Claude Code", isCaller = true),
            "dashboard:${b.user.id}" to SessionHolder("bob", null, isCaller = true)
        )
        fixture.join(b.team, b.user, "eve").let { eve ->
            withContext(RequestContext(Principal(eve.id, "eve", setOf(b.team.id), isLocalOwner = false))) {
                b.state.holders(listOf(session)) shouldBe mapOf(session to SessionHolder("bob", "Claude Code", false))
            }
        }
        a.state.holders(listOf(session)) shouldBe emptyMap()
    }
})
