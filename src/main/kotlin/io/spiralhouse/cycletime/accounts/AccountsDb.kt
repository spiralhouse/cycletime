package io.spiralhouse.cycletime.accounts

import io.spiralhouse.cycletime.domain.services.TimeProvider
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

/** Transaction and audit helpers shared by the account services. */
class AccountsDb(private val database: Database, val time: TimeProvider) {
    suspend fun <T> tx(block: Transaction.() -> T): T =
        newSuspendedTransaction(Dispatchers.IO, database) { block() }

    /** Must be called inside [tx], so the entry commits or rolls back with the change it describes. */
    fun audit(teamId: String?, actorId: String?, action: String, detail: String = "") {
        AccountAuditTable.insert {
            it[AccountAuditTable.teamId] = teamId
            it[AccountAuditTable.actorId] = actorId
            it[AccountAuditTable.action] = action
            it[AccountAuditTable.detail] = detail.take(MAX_DETAIL)
            it[at] = time.now()
        }
    }

    private companion object {
        const val MAX_DETAIL = 500
    }
}
