package io.spiralhouse.cycletime.accounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.spiralhouse.cycletime.accounts.AccountException.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

private suspend fun refused(kind: Kind, block: suspend () -> Unit) {
    shouldThrow<AccountException> { block() }.kind shouldBe kind
}

class AccountServiceTest : StringSpec({
    lateinit var f: TeamFixture

    beforeEach { f = TeamFixture() }
    afterEach { f.close() }

    "the creator of a team is its owner, and the last owner can neither leave nor step down" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        f.server.accounts.membership(ann.id, team.id).role shouldBe Role.OWNER

        refused(Kind.CONFLICT) { f.server.accounts.removeMember(ann.id, team.id, ann.id) }
        refused(Kind.CONFLICT) { f.server.accounts.changeRole(ann.id, team.id, ann.id, Role.MEMBER) }

        val bob = f.join(team, ann, "bob")
        f.server.accounts.changeRole(ann.id, team.id, bob.id, Role.OWNER)
        f.server.accounts.removeMember(ann.id, team.id, ann.id)
        f.server.accounts.members(bob.id, team.id).map { it.user.login } shouldBe listOf("bob")
    }

    "two owners leaving at the same moment still leaves one" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val bob = f.join(team, ann, "bob")
        f.server.accounts.changeRole(ann.id, team.id, bob.id, Role.OWNER)

        val results = coroutineScope {
            listOf(ann, bob).map {
                async(Dispatchers.IO) { runCatching { f.server.accounts.removeMember(it.id, team.id, it.id) } }
            }.awaitAll()
        }
        results.count { it.isSuccess } shouldBe 1
    }

    "admins manage members and admins but never owners, members manage nobody" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val adam = f.join(team, ann, "adam", Role.ADMIN)
        val mia = f.join(team, ann, "mia")

        refused(Kind.FORBIDDEN) { f.server.accounts.changeRole(adam.id, team.id, adam.id, Role.OWNER) }
        refused(Kind.FORBIDDEN) { f.server.accounts.changeRole(adam.id, team.id, mia.id, Role.OWNER) }
        refused(Kind.FORBIDDEN) { f.server.accounts.changeRole(adam.id, team.id, ann.id, Role.MEMBER) }
        refused(Kind.FORBIDDEN) { f.server.accounts.removeMember(adam.id, team.id, ann.id) }
        refused(Kind.FORBIDDEN) { f.server.accounts.invite(adam.id, team.id, Role.OWNER) }
        refused(Kind.FORBIDDEN) { f.server.accounts.invite(mia.id, team.id, Role.MEMBER) }
        refused(Kind.FORBIDDEN) { f.server.accounts.changeRole(mia.id, team.id, mia.id, Role.ADMIN) }
        refused(Kind.FORBIDDEN) { f.server.accounts.removeMember(mia.id, team.id, adam.id) }
        refused(Kind.FORBIDDEN) { f.server.accounts.auditLog(mia.id, team.id) }

        f.server.accounts.changeRole(adam.id, team.id, mia.id, Role.ADMIN)
        f.server.accounts.membership(mia.id, team.id).role shouldBe Role.ADMIN
    }

    "another team does not exist to an outsider, whatever id they use" {
        val ann = f.user("ann")
        val eve = f.user("eve")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val own = f.server.accounts.createTeam(eve.id, "Evil")
        val (token, _) = f.server.credentials.createToken(ann.id, team.id, "ci", 30)
        val (invitation, _) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)

        refused(Kind.NOT_FOUND) { f.server.accounts.membership(eve.id, team.id) }
        refused(Kind.NOT_FOUND) { f.server.accounts.members(eve.id, team.id) }
        refused(Kind.NOT_FOUND) { f.server.accounts.invite(eve.id, team.id, Role.MEMBER) }
        refused(Kind.NOT_FOUND) { f.server.accounts.removeMember(eve.id, team.id, ann.id) }
        refused(Kind.NOT_FOUND) { f.server.credentials.tokens(eve.id, team.id) }
        refused(Kind.NOT_FOUND) { f.server.credentials.createToken(eve.id, team.id, "x", 30) }
        // Ids of another team's records, sent along with one's own team id.
        refused(Kind.NOT_FOUND) { f.server.credentials.revokeToken(eve.id, own.id, token.id) }
        refused(Kind.NOT_FOUND) { f.server.accounts.revokeInvitation(eve.id, own.id, invitation.id) }
        refused(Kind.NOT_FOUND) { f.server.accounts.removeMember(eve.id, own.id, ann.id) }
    }

    "an invitation works once and lapses after seven days or when withdrawn" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val (_, used) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        f.server.accounts.acceptInvitation(f.user("bob").id, used)
        refused(Kind.INVALID) { f.server.accounts.acceptInvitation(f.user("eve").id, used) }

        val (_, expired) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        f.time.advance(7.days)
        refused(Kind.INVALID) { f.server.accounts.acceptInvitation(f.user("eve").id, expired) }

        val (invitation, withdrawn) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        f.server.accounts.revokeInvitation(ann.id, team.id, invitation.id)
        refused(Kind.INVALID) { f.server.accounts.acceptInvitation(f.user("eve").id, withdrawn) }
        refused(Kind.INVALID) { f.server.accounts.previewInvitation("cti_guess") }
    }

    "ten people using one link at once produce one member" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val (_, token) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        val people = (1..10).map { f.user("p$it") }

        coroutineScope {
            people.map {
                async(Dispatchers.IO) { runCatching { f.server.accounts.acceptInvitation(it.id, token) } }
            }.awaitAll()
        }
        f.server.accounts.members(ann.id, team.id) shouldHaveSize 2
    }

    "an existing member keeps their role and does not use up the link" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val (_, token) = f.server.accounts.invite(ann.id, team.id, Role.ADMIN)
        f.server.accounts.acceptInvitation(ann.id, token)
        f.server.accounts.membership(ann.id, team.id).role shouldBe Role.OWNER
        f.server.accounts.acceptInvitation(f.user("bob").id, token)
    }

    "someone removed cannot come back through an invitation they made" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val adam = f.join(team, ann, "adam", Role.ADMIN)
        val (_, stash) = f.server.accounts.invite(adam.id, team.id, Role.ADMIN)
        f.server.accounts.removeMember(ann.id, team.id, adam.id)
        refused(Kind.INVALID) { f.server.accounts.acceptInvitation(adam.id, stash) }
    }

    "a demoted admin's open invitations stop working" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val adam = f.join(team, ann, "adam", Role.ADMIN)
        val (_, stash) = f.server.accounts.invite(adam.id, team.id, Role.ADMIN)
        f.server.accounts.changeRole(ann.id, team.id, adam.id, Role.MEMBER)
        refused(Kind.INVALID) { f.server.accounts.acceptInvitation(f.user("eve").id, stash) }
    }

    "a token is stored only as a hash, records its use, and ends with revocation or expiry" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val (token, secret) = f.server.credentials.createToken(ann.id, team.id, "laptop", 30)
        val stored = transaction(f.database) { ApiTokensTable.selectAll().single()[ApiTokensTable.tokenHash] }
        stored shouldNotContain secret.removePrefix("ctp_")
        stored shouldBe Secrets.hash(secret)

        val principal = f.server.credentials.authenticate(secret, f.config.mcpResource).shouldNotBeNull()
        principal.teamIds shouldBe setOf(team.id)
        principal.isLocalOwner shouldBe false
        val firstUse = f.server.credentials.tokens(ann.id, team.id).single().lastUsedAt.shouldNotBeNull()
        f.time.advance(5.minutes)
        f.server.credentials.authenticate(secret, f.config.mcpResource)
        f.server.credentials.tokens(ann.id, team.id).single().lastUsedAt shouldNotBe firstUse

        f.server.credentials.authenticate(secret + "x", f.config.mcpResource).shouldBeNull()
        f.server.credentials.revokeToken(ann.id, team.id, token.id)
        f.server.credentials.authenticate(secret, f.config.mcpResource).shouldBeNull()

        val (_, short) = f.server.credentials.createToken(ann.id, team.id, "short", 1)
        f.time.advance(1.days)
        f.server.credentials.authenticate(short, f.config.mcpResource).shouldBeNull()
    }

    "removing a member ends their tokens at once, and a token reaches only its own team" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val bob = f.join(team, ann, "bob")
        val own = f.server.accounts.createTeam(bob.id, "Bob's")
        val (_, forAcme) = f.server.credentials.createToken(bob.id, team.id, "a", 30)
        val (_, forOwn) = f.server.credentials.createToken(bob.id, own.id, "b", 30)
        f.server.credentials.authenticate(forAcme, f.config.mcpResource)!!.teamIds shouldBe setOf(team.id)

        f.server.accounts.removeMember(ann.id, team.id, bob.id)

        f.server.credentials.authenticate(forAcme, f.config.mcpResource).shouldBeNull()
        f.server.credentials.authenticate(forOwn, f.config.mcpResource)!!.teamIds shouldBe setOf(own.id)
        // Inviting them back does not revive the old token.
        val (_, again) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        f.server.accounts.acceptInvitation(bob.id, again)
        f.server.credentials.authenticate(forAcme, f.config.mcpResource).shouldBeNull()
    }

    "members see and revoke only their own tokens; admins cannot revoke an owner's" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val adam = f.join(team, ann, "adam", Role.ADMIN)
        val mia = f.join(team, ann, "mia")
        val (owners, _) = f.server.credentials.createToken(ann.id, team.id, "ann", 30)
        val (members, _) = f.server.credentials.createToken(mia.id, team.id, "mia", 30)

        f.server.credentials.tokens(mia.id, team.id).map { it.name } shouldBe listOf("mia")
        f.server.credentials.tokens(adam.id, team.id) shouldHaveSize 2
        refused(Kind.NOT_FOUND) { f.server.credentials.revokeToken(mia.id, team.id, owners.id) }
        refused(Kind.NOT_FOUND) { f.server.credentials.revokeToken(adam.id, team.id, owners.id) }
        f.server.credentials.revokeToken(adam.id, team.id, members.id)
        f.server.credentials.tokens(mia.id, team.id).shouldBeEmpty()
    }

    "without a list of creators only the first team can be created" {
        TeamFixture(teamCreators = emptySet()).use { fresh ->
            val first = fresh.user("ann")
            val second = fresh.user("bob")
            fresh.server.accounts.canCreateTeam(first.id) shouldBe true
            val results = coroutineScope {
                listOf(first, second).map {
                    async(Dispatchers.IO) { runCatching { fresh.server.accounts.createTeam(it.id, "Mine") } }
                }.awaitAll()
            }
            results.count { it.isSuccess } shouldBe 1
            fresh.server.accounts.canCreateTeam(fresh.user("eve").id) shouldBe false
        }
    }

    "only listed GitHub logins create teams when a list is set" {
        TeamFixture(teamCreators = setOf("ann")).use { listed ->
            listed.server.accounts.createTeam(listed.user("Ann").id, "A")
            refused(Kind.FORBIDDEN) { listed.server.accounts.createTeam(listed.user("bob").id, "B") }
        }
    }

    "team changes are recorded in the audit log without secrets" {
        val ann = f.user("ann")
        val team = f.server.accounts.createTeam(ann.id, "Acme")
        val (_, invite) = f.server.accounts.invite(ann.id, team.id, Role.MEMBER)
        val bob = f.user("bob")
        f.server.accounts.acceptInvitation(bob.id, invite)
        val (_, secret) = f.server.credentials.createToken(bob.id, team.id, "ci", 30)
        f.server.accounts.removeMember(ann.id, team.id, bob.id)

        val log = f.server.accounts.auditLog(ann.id, team.id)
        log.map { it.action }.reversed() shouldBe
            listOf("team.create", "invitation.create", "member.join", "token.create", "member.remove")
        log.joinToString { it.detail }.let {
            it shouldNotContain invite
            it shouldNotContain secret
        }
    }
})
