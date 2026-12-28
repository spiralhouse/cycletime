package io.spiralhouse.cycletime.infrastructure.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.sql.SQLException

class RetryingTransactionTest : StringSpec({
    val database = Database.connect("jdbc:h2:mem:retrying;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver")
    afterSpec { TransactionManager.closeAndUnregister(database) }

    fun deadlock() = SQLException("Deadlock detected", "40001")

    "work that collides is started again until it gets through" {
        var runs = 0
        retryingTransaction(database) { if (++runs < 8) throw deadlock() else runs } shouldBe 8
    }

    "work that always collides is given up and reported as busy" {
        var runs = 0
        val error = shouldThrow<SQLException> { retryingTransaction(database) { runs++; throw deadlock() } }

        runs shouldBe 30
        error.isDatabaseBusy() shouldBe true
    }

    "another database error is tried three times, as Exposed does by itself" {
        var runs = 0
        val error = shouldThrow<SQLException> {
            retryingTransaction(database) { runs++; throw SQLException("duplicate row", "23505") }
        }

        runs shouldBe 3
        error.isDatabaseBusy() shouldBe false
    }

    "a lock that was not given in time is reported as busy" {
        val error = shouldThrow<SQLException> {
            retryingTransaction(database) { throw SQLException("Timeout trying to lock table", "HYT00") }
        }

        error.isDatabaseBusy() shouldBe true
    }
})
