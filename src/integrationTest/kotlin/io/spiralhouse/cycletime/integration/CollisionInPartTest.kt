package io.spiralhouse.cycletime.integration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture

private class Missing : RuntimeException("not found")

/** A database of the product's kind, in which two connections can really deadlock. */
private class Contended : AutoCloseable {
    private val provider = DefaultDatabaseProvider(
        DatabaseConfig(
            "jdbc:h2:mem:deadlock-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;" +
                "DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
        )
    )
    private val database = provider.getDatabase()
    val work = ExposedUnitOfWork(database)

    /** How often this side was really given up, so that no test passes on some other error. */
    var deadlocks = 0

    init {
        transaction(database) {
            exec("CREATE TABLE counters (name VARCHAR(10) PRIMARY KEY, n INT)")
            exec("INSERT INTO counters VALUES ('a', 0), ('b', 0)")
            exec("CREATE TABLE notes (name VARCHAR(40) PRIMARY KEY)")
        }
    }

    fun write(name: String) {
        TransactionManager.current().exec("INSERT INTO notes VALUES ('$name')")
    }

    fun read(): List<String> = TransactionManager.current().exec("SELECT name FROM notes ORDER BY name") { rows ->
        buildList { while (rows.next()) add(rows.getString(1)) }
    }!!

    fun stored() = transaction(database) { read() }

    private var other: Connection? = null

    /**
     * Another connection takes row b. To be called before this transaction writes anything: of two
     * deadlocked transactions the database gives up the one that began writing later.
     */
    fun otherTakesB() {
        other = provider.dataSource().connection.also {
            it.createStatement().execute("UPDATE counters SET n = n + 1 WHERE name = 'b'")
        }
    }

    /**
     * A real deadlock: this transaction holds row a and asks for b, the other one asks for a. The
     * database gives this one up, all of it, and the other gets through.
     */
    fun deadlock() {
        val mine = TransactionManager.current()
        val holder = checkNotNull(other)
        mine.exec("UPDATE counters SET n = n + 1 WHERE name = 'a'")
        val theirs = CompletableFuture.runAsync {
            holder.use {
                awaitSomeoneBlocked()
                it.createStatement().execute("UPDATE counters SET n = n + 1 WHERE name = 'a'")
                it.commit()
            }
        }
        try {
            mine.exec("UPDATE counters SET n = n + 1 WHERE name = 'b'")
        } catch (e: SQLException) {
            if (e.sqlState == "40001") deadlocks++
            throw e
        } finally {
            theirs.join()
        }
    }

    private fun awaitSomeoneBlocked() = provider.dataSource().connection.use { watcher ->
        val blocked = watcher.prepareStatement(
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL"
        )
        while (blocked.executeQuery().let { it.next(); it.getInt(1) } == 0) Thread.onSpinWait()
    }

    override fun close() = provider.close()
}

/** What happens to a transaction when the database gives it up while one of its parts is running. */
class CollisionInPartTest : StringSpec({
    "caught, then another error: the whole starts again and the caller never hears the other one" {
        Contended().use { db ->
            var attempts = 0
            db.work.execute {
                if (++attempts == 1) db.otherTakesB()
                db.write("mine")
                runCatching { db.work.execute { if (attempts == 1) db.deadlock() } }
                // The database took this back along with the rest, so it is not there to be found
                if ("mine" !in db.read()) throw Missing()
            }
            attempts shouldBe 2
            db.deadlocks shouldBe 1
            db.stored() shouldBe listOf("mine")
        }
    }

    "three parts deep, a part failing on the way out does not hide the collision or its own error" {
        Contended().use { db ->
            var attempts = 0
            val heard = mutableListOf<Throwable>()
            db.work.execute {
                if (++attempts <= 3) db.otherTakesB()
                db.write("outer")
                try {
                    db.work.execute {
                        db.write("middle")
                        try {
                            db.work.execute { if (attempts <= 3) db.deadlock() }
                        } catch (e: SQLException) {
                            throw Missing()
                        }
                    }
                } catch (e: Exception) {
                    heard += e
                    throw e
                }
            }
            attempts shouldBe 4
            db.deadlocks shouldBe 3
            heard shouldHaveSize 3
            heard.forEach { it.shouldBeInstanceOf<Missing>() }
            db.stored() shouldBe listOf("middle", "outer")
        }
    }

    "a part around the one that collided may end as usual, and the whole still starts again" {
        Contended().use { db ->
            var attempts = 0
            db.work.execute {
                if (++attempts <= 3) db.otherTakesB()
                db.write("outer")
                db.work.execute { runCatching { db.work.execute { if (attempts <= 3) db.deadlock() } } }
            }
            attempts shouldBe 4
            db.deadlocks shouldBe 3
            db.stored() shouldBe listOf("outer")
        }
    }

    "a collision that something has wrapped is still a collision" {
        Contended().use { db ->
            var attempts = 0
            db.work.execute {
                if (++attempts == 1) db.otherTakesB()
                db.write("mine")
                if (attempts == 1) {
                    try {
                        db.deadlock()
                    } catch (e: SQLException) {
                        throw IllegalStateException("could not save", e)
                    }
                }
            }
            attempts shouldBe 2
            db.deadlocks shouldBe 1
            db.stored() shouldBe listOf("mine")
        }
    }

    "a cancelled call stays cancelled, whatever collided before" {
        Contended().use { db ->
            var attempts = 0
            shouldThrow<CancellationException> {
                db.work.execute {
                    attempts++
                    db.otherTakesB()
                    db.write("mine")
                    runCatching { db.work.execute { db.deadlock() } }
                    throw CancellationException("the caller has gone")
                }
            }
            attempts shouldBe 1
            db.deadlocks shouldBe 1
            db.stored() shouldBe emptyList()
        }
    }
})
