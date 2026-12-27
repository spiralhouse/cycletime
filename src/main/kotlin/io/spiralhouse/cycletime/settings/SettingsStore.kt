package io.spiralhouse.cycletime.settings

import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.database.Migration
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.upsert

/** What people chose, one row per choice. No row means the default. Keys are never stored here. */
object SettingsTable : Table("settings") {
    /** `user:<id>` for personal choices, `team:<id>` or `local` for those a team shares. */
    val owner = varchar("owner", 120)
    val name = varchar("name", 40)
    val content = varchar("content", 200)
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(owner, name)
}

val SettingsMigration = Migration(50, "settings") { SchemaUtils.create(SettingsTable) }

class SettingsStore(private val database: Database, private val timeProvider: TimeProvider) {

    suspend fun get(owner: String, name: String): String? = tx {
        SettingsTable.selectAll()
            .where { (SettingsTable.owner eq owner) and (SettingsTable.name eq name) }
            .singleOrNull()?.get(SettingsTable.content)
    }

    suspend fun put(owner: String, name: String, content: String) = tx {
        SettingsTable.upsert {
            it[this.owner] = owner
            it[this.name] = name
            it[this.content] = content
            it[updatedAt] = timeProvider.now()
        }
        Unit
    }

    suspend fun delete(owner: String, name: String) = tx {
        SettingsTable.deleteWhere { (SettingsTable.owner eq owner) and (SettingsTable.name eq name) }
        Unit
    }

    private suspend fun <T> tx(block: suspend () -> T): T =
        if (TransactionManager.currentOrNull() != null) block()
        else newSuspendedTransaction(Dispatchers.IO, database) { block() }
}
