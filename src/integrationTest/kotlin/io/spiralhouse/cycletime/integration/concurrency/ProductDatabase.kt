package io.spiralhouse.cycletime.integration.concurrency

import com.zaxxer.hikari.HikariDataSource
import io.spiralhouse.cycletime.domain.services.MockTimeProvider
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.infrastructure.config.DataHome
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.sql.transactions.TransactionManager
import java.nio.file.Files

/**
 * A database opened the way the program opens a local one: a file, its connection pool, its
 * isolation level and its migrations.
 */
internal class ProductDatabase : AutoCloseable {
    private val folder = Files.createTempDirectory("ct-concurrency")
    private val provider = DefaultDatabaseProvider(
        DatabaseConfig(
            jdbcUrl = RuntimeSettings.fileDatabaseUrl(DataHome(folder)),
            timeProvider = MockTimeProvider()
        )
    )
    val database = provider.getDatabase()

    /** Connections handed out and not yet returned. */
    val connectionsInUse: Int get() = (provider.dataSource() as HikariDataSource).hikariPoolMXBean.activeConnections

    override fun close() {
        TransactionManager.closeAndUnregister(database)
        provider.close()
        folder.toFile().deleteRecursively()
    }
}

/** Runs [work] for 1..[times] at the same time, on real threads. */
internal suspend fun <T> atOnce(times: Int, work: suspend (Int) -> T): List<T> =
    coroutineScope { (1..times).map { async(Dispatchers.IO) { work(it) } }.awaitAll() }
