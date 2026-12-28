package io.spiralhouse.cycletime.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.accounts.tenancy.Tenancy
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.settings.SettingsStore
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

private class Refused : RuntimeException("refused")

/** A database of the product's kind that counts the connections taken from its pool. */
private class Counted : AutoCloseable {
    private val provider = DefaultDatabaseProvider(
        DatabaseConfig("jdbc:h2:mem:nested-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
    )
    val taken = AtomicInteger()
    val database: Database = provider.dataSource().let { pool ->
        Database.connect(object : DataSource by pool {
            override fun getConnection(): Connection = pool.connection.also { taken.incrementAndGet() }
        })
    }
    val work = ExposedUnitOfWork(database)

    init {
        transaction(database) { exec("CREATE TABLE notes (name VARCHAR(40) PRIMARY KEY)") }
    }

    fun write(name: String) {
        TransactionManager.current().exec("INSERT INTO notes VALUES ('$name')")
    }

    fun read(): List<String> = TransactionManager.current().exec("SELECT name FROM notes ORDER BY name") { rows ->
        buildList { while (rows.next()) add(rows.getString(1)) }
    }!!

    fun stored() = transaction(database) { read() }

    /** Every way the product opens a transaction, each of which may be asked for inside another. */
    val ways: Map<String, suspend (suspend () -> Unit) -> Unit> = mapOf(
        "a unit of work" to { block -> work.execute { block() } },
        // AccountsDb takes a block that cannot suspend
        "the account services" to { block -> AccountsDb(database, SystemTimeProvider()).tx { runBlocking { block() } } },
        "the tenant rule" to { block -> Tenancy(database).tx { block() } },
        "a settings lock" to { block -> SettingsStore(database, SystemTimeProvider()).alone(listOf("local")) { block() } }
    )

    override fun close() = provider.close()
}

class NestedTransactionTest : StringSpec({
    "a transaction inside another takes no second connection" {
        Counted().use { db ->
            db.ways.forEach { (name, inner) ->
                val before = db.taken.get()
                db.work.execute {
                    db.write("outer of $name")
                    inner { db.write("inner of $name") }
                }
                (name to db.taken.get() - before) shouldBe (name to 1)
            }
        }
    }

    "the inner part sees what the outer one has written and not yet committed" {
        Counted().use { db ->
            db.work.execute {
                db.write("mine")
                db.work.execute { db.read() shouldBe listOf("mine") }
            }
        }
    }

    "a failure of the outer part takes the inner work back too" {
        Counted().use { db ->
            db.ways.forEach { (name, outer) ->
                shouldThrow<Refused> {
                    outer {
                        db.work.execute { db.write("done inside $name") }
                        throw Refused()
                    }
                }
                (name to db.stored()) shouldBe (name to emptyList<String>())
            }
        }
    }

    "a caught failure of an inner part takes back all of that part and nothing else" {
        Counted().use { db ->
            db.work.execute {
                db.write("kept before")
                shouldThrow<Refused> {
                    db.work.execute {
                        db.write("half")
                        db.work.execute { db.write("of the half") }
                        throw Refused()
                    }
                }
                db.read() shouldBe listOf("kept before")
                shouldThrow<SQLException> {
                    db.work.execute {
                        db.write("other half")
                        db.write("kept before")
                    }
                }
                db.write("kept after")
            }
            db.stored() shouldBe listOf("kept after", "kept before")
        }
    }

    "a collision inside starts the whole again, once, and the inner part does not repeat by itself" {
        Counted().use { db ->
            var outer = 0
            var inner = 0
            db.work.execute {
                outer++
                db.write("outer")
                db.work.execute {
                    db.write("inner")
                    if (++inner == 1) throw SQLException("deadlock", "40001")
                }
            }
            outer to inner shouldBe (2 to 2)
            db.stored() shouldBe listOf("inner", "outer")
        }
    }

    "a collision somebody catches still starts the whole again, as the database may have taken all of it back" {
        Counted().use { db ->
            var attempts = 0
            db.work.execute {
                db.write("outer")
                if (++attempts == 1) {
                    runCatching { db.work.execute { throw SQLException("concurrent update", "90131") } }
                    db.write("after the collision")
                }
            }
            attempts shouldBe 2
            db.stored() shouldBe listOf("outer")
        }
    }

    "a transaction on another database is not taken for part of this one" {
        Counted().use { here ->
            Counted().use { there ->
                shouldThrow<Refused> {
                    here.work.execute {
                        there.work.execute { there.write("elsewhere") }
                        throw Refused()
                    }
                }
                there.stored() shouldBe listOf("elsewhere")
            }
        }
    }
})
