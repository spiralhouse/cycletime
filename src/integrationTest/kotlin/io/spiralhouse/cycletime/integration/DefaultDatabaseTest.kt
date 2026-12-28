package io.spiralhouse.cycletime.integration

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.concurrent.Executors

/** Guards what ProjectConfig sets up; it can only fail when no other database happens to be open. */
class DefaultDatabaseTest : StringSpec({
    "a thread that looked for a transaction before a database was opened can use it afterwards" {
        val thread = Executors.newSingleThreadExecutor()
        try {
            thread.submit { TransactionManager.currentOrNull() }.get()
            val database = Database.connect("jdbc:h2:mem:opened_later", driver = "org.h2.Driver")
            try {
                thread.submit<Int> { transaction(database) { exec("SELECT 1") { it.next(); it.getInt(1) }!! } }.get() shouldBe 1
            } finally {
                TransactionManager.closeAndUnregister(database)
            }
        } finally {
            thread.shutdown()
        }
    }
})
