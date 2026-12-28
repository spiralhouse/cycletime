package io.spiralhouse.cycletime.billing

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.infrastructure.database.IssueLabelsTable
import io.spiralhouse.cycletime.infrastructure.database.IssuesTable
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.kotest.matchers.collections.shouldContain
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.Team
import io.spiralhouse.cycletime.accounts.TeamFixture
import io.spiralhouse.cycletime.accounts.User
import io.spiralhouse.cycletime.accounts.browser
import io.spiralhouse.cycletime.accounts.csrf
import io.spiralhouse.cycletime.accounts.post
import io.spiralhouse.cycletime.accounts.signIn
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private class Paying(val stripe: FakeStripe, val f: TeamFixture, val owner: User, val team: Team) {
    val billing get() = f.server.billing
    val page get() = "/teams/${team.id}/billing"

    /** The owner goes to Checkout and pays there. */
    suspend fun subscribe(): FakeStripe.Subscription {
        billing.checkoutUrl(owner.id, team.id)
        return stripe.completeCheckout(stripe.sessions.last(), f.time.now().epochSeconds)
    }

    suspend fun ApplicationTestBuilder.deliver(
        payload: String,
        signature: String = stripe.signature(payload, f.time.now().epochSeconds)
    ): HttpResponse = client.post("/billing/webhook") {
        header("Stripe-Signature", signature)
        setBody(payload)
    }

    fun event(id: String, type: String, subscription: FakeStripe.Subscription) =
        stripe.event(id, type) {
            put("id", subscription.id)
            put("customer", subscription.customer)
        }
}

private fun paying(block: suspend Paying.() -> Unit): suspend () -> Unit = {
    FakeStripe().use { stripe ->
        TeamFixture(stripe = stripe).use { f ->
            val owner = f.user("ann")
            Paying(stripe, f, owner, f.server.accounts.createTeam(owner.id, "Acme")).block()
        }
    }
}

private const val ISSUES = 250
private const val ISSUES_LAST = ISSUES - 1

class BillingTest : StringSpec({

    "a new team has 14 days free and then is read-only, without losing anything" {
        paying {
            billing.access(team.id).writable shouldBe true
            f.time.advance(14.days - 1.seconds)
            billing.access(team.id).writable shouldBe true
            f.time.advance(1.seconds)
            billing.access(team.id).let {
                it.writable shouldBe false
                it.reason shouldContain "exported"
            }
        }()
    }

    "checkout asks for \$16 per member per month, carries the unused trial over, and reuses price and customer" {
        paying {
            f.join(team, owner, "bob")
            f.time.advance(2.days)
            billing.checkoutUrl(owner.id, team.id) shouldContain "https://checkout.stripe.com/"
            billing.checkoutUrl(owner.id, team.id)

            stripe.prices.single().form.let {
                it["unit_amount"] shouldBe "1600"
                it["currency"] shouldBe "usd"
                it["recurring[interval]"] shouldBe "month"
                it["lookup_key"] shouldBe "cycletime_team_seat_monthly"
            }
            stripe.customers.size shouldBe 1
            stripe.sessions.last().form.let {
                it["mode"] shouldBe "subscription"
                it["line_items[0][quantity]"] shouldBe "2"
                it["subscription_data[trial_end]"] shouldBe
                    (f.time.now() + 12.days).epochSeconds.toString()
                it["success_url"] shouldBe "${f.config.baseUrl}$page?checkout=done"
            }
            stripe.apiVersions shouldBe setOf(StripeClient.API_VERSION)

            // With less than two days of trial left Checkout would refuse a trial end.
            f.time.advance(11.days)
            billing.checkoutUrl(owner.id, team.id)
            stripe.sessions.last().form["subscription_data[trial_end]"].shouldBeNull()
        }()
    }

    "only owners manage billing, and a team is never subscribed twice" {
        paying {
            val admin = f.join(team, owner, "adam", Role.ADMIN)
            val outsider = f.user("eve")
            shouldThrow<AccountException> { billing.checkoutUrl(admin.id, team.id) }.kind shouldBe
                AccountException.Kind.FORBIDDEN
            shouldThrow<AccountException> { billing.checkoutUrl(outsider.id, team.id) }.kind shouldBe
                AccountException.Kind.NOT_FOUND
            shouldThrow<AccountException> { billing.portalUrl(owner.id, team.id) }
            subscribe()
            shouldThrow<AccountException> { billing.checkoutUrl(owner.id, team.id) }.kind shouldBe
                AccountException.Kind.CONFLICT
            billing.portalUrl(owner.id, team.id) shouldContain "https://billing.stripe.com/"
            stripe.sessions shouldHaveSize 1
        }()
    }

    "a signed webhook unlocks the team, once, from what Stripe says now" {
        paying {
            f.time.advance(20.days)
            billing.access(team.id).writable shouldBe false
            val subscription = subscribe()
            f.web {
                val created = event("evt_1", "customer.subscription.created", subscription)
                deliver(created).status shouldBe HttpStatusCode.OK
                billing.access(team.id).writable shouldBe true
                deliver(created).status shouldBe HttpStatusCode.OK

                subscription.status = "canceled"
                deliver(event("evt_3", "customer.subscription.deleted", subscription))
                billing.access(team.id).writable shouldBe false
                // An older event arriving late cannot bring it back: the state is read from Stripe.
                deliver(event("evt_2", "customer.subscription.updated", subscription))
                billing.access(team.id).writable shouldBe false
            }
        }()
    }

    "a webhook with a wrong, old, missing or altered signature changes nothing" {
        paying {
            f.time.advance(20.days)
            val subscription = subscribe()
            f.web {
                val body = event("evt_1", "customer.subscription.created", subscription)
                val now = f.time.now().epochSeconds
                listOf(
                    "",
                    "t=$now",
                    stripe.signature(body, now, "whsec_wrong"),
                    stripe.signature(body, now - 301),
                    stripe.signature("$body ", now),
                    "t=$now,v0=abc"
                ).forEach { deliver(body, it).status shouldBe HttpStatusCode.BadRequest }
                billing.access(team.id).writable shouldBe false

                val live = body.replace("\"livemode\":false", "\"livemode\":true")
                deliver(live).status shouldBe HttpStatusCode.BadRequest
                deliver(body).status shouldBe HttpStatusCode.OK
                billing.access(team.id).writable shouldBe true
            }
        }()
    }

    "when Stripe cannot be read the webhook asks to be sent again, and then works" {
        paying {
            f.time.advance(20.days)
            val subscription = subscribe()
            f.web {
                val body = event("evt_1", "customer.subscription.created", subscription)
                stripe.down = true
                deliver(body).status shouldBe HttpStatusCode.ServiceUnavailable
                stripe.down = false
                deliver(body).status shouldBe HttpStatusCode.OK
                billing.access(team.id).writable shouldBe true
            }
        }()
    }

    "an event for a customer this server does not know is ignored" {
        paying {
            f.web {
                val body = stripe.event("evt_9", "customer.subscription.updated") { put("customer", "cus_else") }
                deliver(body).status shouldBe HttpStatusCode.OK
            }
        }()
    }

    "a failed payment gives seven days of grace before the team is read-only" {
        paying {
            f.time.advance(20.days)
            val subscription = subscribe()
            billing.refresh(team.id)
            subscription.status = "past_due"
            billing.refresh(team.id)
            billing.access(team.id).writable shouldBe true
            f.time.advance(6.days)
            billing.refresh(team.id)
            billing.access(team.id).writable shouldBe true
            f.time.advance(1.days + 1.minutes)
            billing.access(team.id).writable shouldBe false
            subscription.status = "active"
            billing.refresh(team.id)
            billing.access(team.id).writable shouldBe true
        }()
    }

    "seats follow members with proration, and catch up after an outage" {
        paying {
            subscribe()
            billing.refresh(team.id)
            stripe.seatUpdates.shouldBeEmpty()

            val bob = f.join(team, owner, "bob")
            stripe.subscriptions.single().quantity shouldBe 2
            stripe.seatUpdates.single()["proration_behavior"] shouldBe "create_prorations"
            f.server.accounts.removeMember(owner.id, team.id, bob.id)
            stripe.subscriptions.single().quantity shouldBe 1

            stripe.down = true
            f.join(team, owner, "carol")
            f.server.accounts.members(owner.id, team.id) shouldHaveSize 2
            stripe.subscriptions.single().quantity shouldBe 1
            stripe.down = false
            billing.refresh(team.id)
            stripe.subscriptions.single().quantity shouldBe 2
        }()
    }

    "the billing page says plainly when payment is not set up, and offers no way to pay" {
        TeamFixture().use { f ->
            val owner = f.user("ann")
            val team = f.server.accounts.createTeam(owner.id, "Acme")
            f.web {
                val web = browser()
                web.signIn(f, "ann")
                val page = web.get("/teams/${team.id}/billing").bodyAsText()
                page shouldContain "Payment is not set up on this server"
                page shouldNotContain "Subscribe with Stripe"
                web.post("/teams/${team.id}/billing/checkout", web.csrf()).status shouldBe HttpStatusCode.Conflict
                web.post("/billing/webhook") { setBody("{}") }.status shouldBe HttpStatusCode.NotFound
            }
        }
    }

    "the billing page sends the owner to Stripe, and coming back proves nothing by itself" {
        paying {
            f.web {
                val web = browser()
                web.signIn(f, "ann")
                web.get(page).let {
                    it.bodyAsText() shouldContain "Stripe test mode"
                    it.headers["Content-Security-Policy"]!! shouldContain "https://checkout.stripe.com"
                }
                web.get("$page?checkout=done").bodyAsText() shouldContain "has not confirmed a subscription"
                val checkout = web.post("$page/checkout", web.csrf(page))
                checkout.status shouldBe HttpStatusCode.SeeOther
                checkout.headers[HttpHeaders.Location]!! shouldContain "checkout.stripe.com"
                stripe.completeCheckout(stripe.sessions.last(), f.time.now().epochSeconds)
                web.get("$page?checkout=done").bodyAsText() shouldContain "Subscription: trialing, 1 seats"
            }
        }()
    }

    "an unpaid team can still download everything, and only its members can" {
        paying {
            f.time.advance(30.days)
            f.web {
                val web = browser()
                web.signIn(f, "ann")
                val export = web.get("/teams/${team.id}/export")
                export.status shouldBe HttpStatusCode.OK
                export.headers[HttpHeaders.ContentDisposition]!! shouldContain "attachment"
                export.bodyAsText() shouldContain "\"team\":\"Acme\""
                val stranger = browser()
                stranger.signIn(f, "eve")
                stranger.get("/teams/${team.id}/export").status shouldBe HttpStatusCode.NotFound
            }
        }()
    }

    "an export holds every row, and a team has one download at a time" {
        paying {
            f.web {
                val web = browser()
                web.signIn(f, "ann")
                transaction(f.database) {
                    ProjectsTable.insert {
                        it[id] = "p1"
                        it[name] = "Big"
                        it[teamId] = team.id
                        it[createdAt] = f.time.now()
                        it[updatedAt] = f.time.now()
                    }
                    repeat(ISSUES) { n ->
                        IssuesTable.insert {
                            it[id] = "i$n"
                            it[projectId] = "p1"
                            it[title] = "Issue $n"
                            it[description] = "a \"quoted\"\nline \\ $n"
                            it[type] = "story"
                            it[createdAt] = f.time.now()
                            it[updatedAt] = f.time.now()
                        }
                    }
                    IssueLabelsTable.insert {
                        it[issueId] = "i$ISSUES_LAST"
                        it[label] = "urgent"
                    }
                }

                val export = Json.parseToJsonElement(web.get("/teams/${team.id}/export").bodyAsText()).jsonObject
                export.getValue("projects").jsonArray.size shouldBe 1
                export.getValue("issues").jsonArray.map {
                    it.jsonObject.getValue("description").jsonPrimitive.content
                } shouldContain "a \"quoted\"\nline \\ $ISSUES_LAST"
                export.getValue("issues").jsonArray.size shouldBe ISSUES
                export.getValue("dependencies").jsonArray.size shouldBe 0
                export.getValue("labels").jsonArray.size shouldBe 1

                f.server.export.alone(team.id) {
                    web.get("/teams/${team.id}/export").status shouldBe HttpStatusCode.TooManyRequests
                    val stranger = browser()
                    stranger.signIn(f, "eve")
                    stranger.get("/teams/${team.id}/export").status shouldBe HttpStatusCode.NotFound
                } shouldBe true
                web.get("/teams/${team.id}/export").status shouldBe HttpStatusCode.OK
                f.server.gate.used shouldBe 0
            }
        }()
    }

    "what a killed server left of an export is removed at start, and new ones are private" {
        TeamFixture().use { fixture ->
            val folder = Files.createTempDirectory("exports")
            val left = Files.writeString(folder.resolve("cycletime-export-1.json"), "a team's data")
            val other = Files.writeString(folder.resolve("notes.txt"), "not ours")

            val export = TeamExport(AccountsDb(fixture.database, fixture.time), folder)

            Files.exists(left) shouldBe false
            Files.exists(other) shouldBe true
            val file = export.newFile()
            Files.getPosixFilePermissions(file) shouldBe PosixFilePermissions.fromString("rw-------")
            Files.getPosixFilePermissions(folder) shouldBe PosixFilePermissions.fromString("rwx------")
            folder.toFile().deleteRecursively()
        }
    }

    "live keys are refused unless explicitly allowed, and half a configuration is refused" {
        fun settings(vararg env: Pair<String, String>) = StripeSettings.fromEnvironment(mapOf(*env)::get)
        settings().shouldBeNull()
        settings("STRIPE_SECRET_KEY" to "sk_test_1", "STRIPE_WEBHOOK_SECRET" to "w")!!.testMode shouldBe true
        listOf("sk_live_1", "rk_live_1", "pk_test_1", "nonsense").forEach { key ->
            shouldThrow<IllegalArgumentException> {
                settings("STRIPE_SECRET_KEY" to key, "STRIPE_WEBHOOK_SECRET" to "w")
            }
        }
        shouldThrow<IllegalArgumentException> { settings("STRIPE_SECRET_KEY" to "sk_test_1") }
        shouldThrow<IllegalArgumentException> { settings("STRIPE_WEBHOOK_SECRET" to "w") }
        settings(
            "STRIPE_SECRET_KEY" to "sk_live_1",
            "STRIPE_WEBHOOK_SECRET" to "w",
            "CYCLETIME_ALLOW_LIVE_BILLING" to "true"
        ).toString() shouldNotContain "sk_live_1"
    }
})
