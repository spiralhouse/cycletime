package io.spiralhouse.cycletime.infrastructure.database

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory

/** The database was written by a newer program; opening it could damage it. */
class NewerDatabaseException(unknown: Collection<Int>) : IllegalStateException(
    "This database was written by a newer version of CycleTime (schema changes " +
        "${unknown.sorted().joinToString()} are unknown to this one). Update CycleTime; nothing was changed."
)

/** Applies the migrations a database has not had yet, each in its own transaction. */
class MigrationRunner(
    private val database: Database,
    private val migrations: List<Migration> = Migrations.ALL
) {
    private val logger = LoggerFactory.getLogger(MigrationRunner::class.java)

    init {
        val twice = migrations.groupBy { it.version }.filterValues { it.size > 1 }.keys
        require(twice.isEmpty()) { "Migration numbers used twice: $twice" }
    }

    /**
     * Returns the migrations still to run, in order.
     *
     * @throws NewerDatabaseException if the database has one this program does not know
     */
    fun pending(): List<Migration> {
        val applied = transaction(database) { appliedVersions() }
        val unknown = applied - migrations.map { it.version }.toSet()
        if (unknown.isNotEmpty()) throw NewerDatabaseException(unknown)
        return migrations.filter { it.version !in applied }.sortedBy { it.version }
    }

    /** True if the database already holds data from an earlier run of CycleTime. */
    fun hasExistingData(): Boolean = transaction(database) { tableExists("projects") }

    fun migrate(): List<Int> {
        val pending = pending()
        if (pending.isEmpty()) return emptyList()
        transaction(database) {
            exec(
                "CREATE TABLE IF NOT EXISTS schema_migrations (version INT PRIMARY KEY, " +
                    "name VARCHAR(200) NOT NULL, applied_at TIMESTAMP NOT NULL)"
            )
        }
        for (migration in pending) {
            logger.info("Applying migration ${migration.version}: ${migration.name}")
            transaction(database) {
                maxAttempts = 1
                migration.apply(this)
                val name = migration.name.replace("'", "''").take(200)
                exec(
                    "INSERT INTO schema_migrations (version, name, applied_at) " +
                        "VALUES (${migration.version}, '$name', CURRENT_TIMESTAMP)"
                )
            }
        }
        return pending.map { it.version }
    }

    private fun Transaction.appliedVersions(): Set<Int> {
        if (!tableExists("schema_migrations")) return emptySet()
        return exec("SELECT version FROM schema_migrations") { rows ->
            buildSet { while (rows.next()) add(rows.getInt(1)) }
        }.orEmpty()
    }

    private fun Transaction.tableExists(name: String): Boolean =
        exec(
            "SELECT COUNT(*) FROM information_schema.tables " +
                "WHERE LOWER(table_schema) = 'public' AND LOWER(table_name) = '$name'"
        ) { rows -> rows.next() && rows.getInt(1) > 0 } == true
}
