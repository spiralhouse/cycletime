package io.spiralhouse.cycletime.billing

import io.spiralhouse.cycletime.accounts.TeamsTable
import io.spiralhouse.cycletime.infrastructure.database.Migration
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

/** One row per team that has started paying: the last state read from Stripe. */
object SubscriptionsTable : Table("subscriptions") {
    val teamId = varchar("team_id", 36).references(TeamsTable.id)
    val customerId = varchar("stripe_customer_id", 100).uniqueIndex()
    val subscriptionId = varchar("stripe_subscription_id", 100).nullable()
    val itemId = varchar("stripe_item_id", 100).nullable()
    val status = varchar("status", 30).nullable()
    val quantity = integer("quantity").default(0)
    val currentPeriodEnd = timestamp("current_period_end").nullable()
    val cancelAtPeriodEnd = bool("cancel_at_period_end").default(false)
    val pastDueSince = timestamp("past_due_since").nullable()
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(teamId)
}

/** Webhook events seen, so each is processed once. */
object BillingEventsTable : Table("billing_events") {
    val eventId = varchar("event_id", 100)
    val type = varchar("type", 80)
    val receivedAt = timestamp("received_at")
    val processedAt = timestamp("processed_at").nullable()

    override val primaryKey = PrimaryKey(eventId)
}

val BILLING_TABLES: List<Table> = listOf(SubscriptionsTable, BillingEventsTable)

val Billing40 = Migration(40, "billing tables") {
    SchemaUtils.create(*BILLING_TABLES.toTypedArray())
}
