package io.spiralhouse.cycletime.accounts

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedSessionRepository
import io.spiralhouse.cycletime.accounts.tenancy.Tenancy
import io.spiralhouse.cycletime.accounts.tenancy.asTeam
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.domain.entities.Session
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedSessionRepository
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class SessionOwnerTest : StringSpec({

    "a session stays its user's through every later use, and the clean-up can still end it" {
        TeamFixture().use { fixture ->
            val ann = fixture.user("ann")
            val team = fixture.server.accounts.createTeam(ann.id, "Acme")
            val bob = fixture.join(team, ann, "bob")
            val tenancy = Tenancy(fixture.database)
            // As a server started afresh has it: nothing but the database to go by.
            fun sessions() = TenantScopedSessionRepository(
                ExposedSessionRepository(fixture.time, fixture.database), tenancy
            )
            suspend fun <T> by(user: User, block: suspend TenantScopedSessionRepository.() -> T): T =
                withContext(RequestContext(Principal(user.id, user.login, setOf(team.id), isLocalOwner = false))) {
                    sessions().block()
                }

            val session = Session.create(projectId = null, timeProvider = fixture.time)
            by(ann) { save(session) }
            fixture.time.advance(2.hours)
            session.touch()
            by(ann) { save(session) }
            // The server's own work on the team's data does not take the session over either.
            asTeam(team.id, "retention") { sessions().save(session) }

            by(ann) { findByKey(session.sessionKey) }.shouldNotBeNull()
            by(bob) { findByKey(session.sessionKey) }.shouldBeNull()
            by(bob) { findAll() }.shouldBeEmpty()
            by(bob) { delete(session.sessionKey) }
            by(bob) { deleteExpiredSessions(fixture.time.now() + 1.days) } shouldBe 0
            runCatching { by(bob) { save(session) } }.isFailure shouldBe true
            by(ann) { findByKey(session.sessionKey) }.shouldNotBeNull()

            asTeam(team.id, "retention") { sessions().deleteExpiredSessions(fixture.time.now() + 1.days) } shouldBe 1
        }
    }
})
