package io.spiralhouse.cycletime.integration.database

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.database.NewerDatabaseException
import io.spiralhouse.cycletime.infrastructure.database.UnusableDatabaseException
import io.spiralhouse.cycletime.infrastructure.database.rootReason
import io.spiralhouse.cycletime.infrastructure.database.unusableDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException

private fun url(folder: Path) =
    "jdbc:h2:file:${folder.resolve("cycletime")};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"

private fun open(folder: Path, backups: Path? = folder.resolve("backups")) =
    DefaultDatabaseProvider(DatabaseConfig(jdbcUrl = url(folder), backupDirectory = backups))

private fun sql(folder: Path, vararg statements: String): List<String> =
    DriverManager.getConnection(url(folder)).use { connection ->
        connection.createStatement().use { statement ->
            statements.flatMap { text ->
                if (!statement.execute(text)) return@flatMap emptyList()
                statement.resultSet.use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }
        }
    }

private fun oldDatabase(): Path {
    val folder = Files.createTempDirectory("failing-upgrade")
    requireNotNull(object {}.javaClass.getResourceAsStream("/upgrade/old-535895e.mv.db")).use {
        Files.copy(it, folder.resolve("cycletime.mv.db"))
    }
    return folder
}

/** What the person is told, and what becomes of the data, when the database cannot be used. */
class DatabaseStartupFailureTest : StringSpec({
    "a failed upgrade puts the database back as it was and says how to return" {
        val folder = oldDatabase()
        // In the way of a later migration, which wants an index on a column this table lacks.
        sql(folder, "DROP TABLE IF EXISTS issue_labels", "CREATE TABLE issue_labels (unexpected INT)")
        val tables = "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY 1"
        val before = sql(folder, tables)

        val message = shouldThrow<UnusableDatabaseException> { open(folder) }.message!!

        message shouldContain "could not upgrade its database"
        message shouldContain "It is as it was before"
        message shouldContain "cycletime restore \""
        sql(folder, tables) shouldBe before
        sql(folder, "SELECT COUNT(*) FROM projects") shouldBe listOf("2")
    }

    "a database from a newer version is refused and not changed" {
        val folder = Files.createTempDirectory("newer")
        open(folder).close()
        sql(folder, "INSERT INTO schema_migrations (version, name, applied_at) VALUES (9999, 'x', CURRENT_TIMESTAMP)")

        shouldThrow<NewerDatabaseException> { open(folder) }.message!! shouldContain "Update CycleTime"

        sql(folder, "SELECT COUNT(*) FROM schema_migrations WHERE version = 9999") shouldBe listOf("1")
    }

    "a damaged file is reported with the newest backup to go back to" {
        val folder = Files.createTempDirectory("damaged")
        val file = Files.writeString(folder.resolve("cycletime.mv.db"), "not a database")
        val backups = Files.createDirectories(folder.resolve("backups"))
        val backup = Files.writeString(backups.resolve("cycletime-daily-20260101-000000000.zip"), "PK")

        val message = shouldThrow<UnusableDatabaseException> { open(folder) }.message!!

        message shouldContain "cannot open its database"
        message shouldContain "Database file: $file"
        message shouldContain "cycletime restore \"$backup\""
        Files.readString(file) shouldBe "not a database"
    }

    "a damaged file without any backup can be set aside" {
        val folder = Files.createTempDirectory("damaged-alone")
        val file = Files.writeString(folder.resolve("cycletime.mv.db"), "not a database")

        val message = shouldThrow<UnusableDatabaseException> { open(folder) }.message!!

        message shouldContain "There is no backup"
        message shouldContain "mv \"$file\" \"$file.damaged\""
    }

    "a file that another program holds is not called damaged" {
        val held = SQLException("Database may be already in use", "90020", 90020)

        val message = unusableDatabase(Path.of("/data/cycletime.mv.db"), null, RuntimeException(held)).message!!

        message shouldContain "Another program has the file open"
        message shouldNotContain "mv "
    }

    "the reason given is the innermost one, on one line" {
        rootReason(RuntimeException("outer", IllegalStateException("inner\ndetail"))) shouldBe "inner"
        rootReason(java.nio.file.AccessDeniedException("/x")) shouldBe "AccessDeniedException /x"
        rootReason(RuntimeException()) shouldBe "RuntimeException"
    }

    "a failure with no file behind it is an initialization failure" {
        shouldThrow<IllegalStateException> {
            DefaultDatabaseProvider(DatabaseConfig(jdbcUrl = "jdbc:h2:mem:bad;NO_SUCH_SETTING=1"))
        }.message!! shouldContain "initialization failed"
    }

    "settings that cannot work are refused by name before anything is opened" {
        val h2 = "jdbc:h2:mem:settings"
        val refused = mapOf(
            "cannot be blank" to DatabaseConfig(jdbcUrl = " "),
            "must start with 'jdbc:'" to DatabaseConfig(jdbcUrl = "h2:mem:x"),
            "driver cannot be blank" to DatabaseConfig(jdbcUrl = "jdbc:postgresql://h/d", driver = ""),
            "driver class not found" to DatabaseConfig(jdbcUrl = "jdbc:postgresql://h/d", driver = "no.Such"),
            "maxPoolSize must be positive" to DatabaseConfig(jdbcUrl = h2, maxPoolSize = 0),
            "minPoolSize cannot be negative" to DatabaseConfig(jdbcUrl = h2, minPoolSize = -1),
            "cannot be greater than" to DatabaseConfig(jdbcUrl = h2, maxPoolSize = 1, minPoolSize = 2)
        )
        for ((reason, config) in refused) {
            shouldThrow<IllegalArgumentException> { DefaultDatabaseProvider(config) }.message!! shouldContain reason
        }
    }

    "a closed database is not ready" {
        val provider = DefaultDatabaseProvider(DatabaseConfig(jdbcUrl = "jdbc:h2:mem:ready;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"))
        provider.isReady() shouldBe true
        provider.close()
        provider.close()
        provider.isReady() shouldBe false
    }
})
