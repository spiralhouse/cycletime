package io.spiralhouse.cycletime.infrastructure.persistence

import kotlinx.coroutines.delay
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import java.sql.SQLException
import kotlin.random.Random

private const val ATTEMPTS = 30

// What Exposed itself allows any other database error, such as two inserts of one new row
private const val ATTEMPTS_OTHERWISE = 3
private const val MAX_WAIT_MILLIS = 100L

// H2: deadlock, "another transaction updated this row", and a lock not given in time
private val COLLISIONS = setOf("40001", "90131")
private val BUSY = COLLISIONS + "HYT00"

private fun Throwable.hasSqlState(states: Set<String>): Boolean =
    generateSequence(this) { it.cause }.any { it is SQLException && it.sqlState in states }

/** What to tell whoever asked for work that [isDatabaseBusy]. */
const val DATABASE_BUSY_MESSAGE = "Other work was changing the same data, so nothing was saved. Try again"

/** Whether the work was given up because other work was changing the same rows. */
fun Throwable.isDatabaseBusy(): Boolean = hasSqlState(BUSY)

/**
 * A transaction that starts again when it collides with another writer, running the whole block
 * anew: the block must not change anything outside itself except the database. Inside a transaction
 * that is already running, the block joins it and the outer one does the starting again.
 */
internal suspend fun <T> retryingTransaction(
    database: Database,
    block: suspend Transaction.() -> T
): T {
    if (TransactionManager.currentOrNull() != null) {
        return newSuspendedTransaction(transactionContext(), database, statement = block)
    }
    var attempt = 1
    while (true) {
        try {
            return newSuspendedTransaction(transactionContext(), database) {
                maxAttempts = 1
                block()
            }
        } catch (e: SQLException) {
            waitOrGiveUp(e, attempt++)
        }
    }
}

private suspend fun waitOrGiveUp(error: SQLException, attempt: Int) {
    val allowed = if (error.hasSqlState(COLLISIONS)) ATTEMPTS else ATTEMPTS_OTHERWISE
    if (attempt >= allowed) throw error
    // Waits differ, so that the same writers do not meet again
    delay(Random.nextLong(1, minOf(MAX_WAIT_MILLIS, attempt * 5L) + 1))
}
