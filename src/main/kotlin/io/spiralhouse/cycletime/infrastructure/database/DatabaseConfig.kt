package io.spiralhouse.cycletime.infrastructure.database

class DatabaseConfig(
    val jdbcUrl: String = "jdbc:h2:file:./cycletime;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE;LOCK_TIMEOUT=5000",
    val driver: String = "org.h2.Driver",
    /**
     * Maximum number of connections in the HikariCP connection pool.
     * 
     * ## Sizing Guidelines
     * 
     * **Formula**: connections = (core_count * 2) + effective_spindle_count
     * - For SSDs: effective_spindle_count = 1
     * - For spinning disks: effective_spindle_count = number of disks
     * 
     * **Examples**:
     * - 4-core CPU with SSD: (4 * 2) + 1 = 9 connections
     * - 8-core CPU with SSD: (8 * 2) + 1 = 17 connections
     * 
     * **Production Recommendations**:
     * - Web applications: 20-30 connections typically sufficient
     * - Batch processing: May need 50-100+ based on workload
     * - Microservices: 10-20 connections (lower due to distributed nature)
     * 
     * **Monitoring Considerations**:
     * - Track pool exhaustion events (when all connections are in use)
     * - Monitor average connection acquisition time
     * - Set alerts for connection leak detection (connections not returned)
     * - Use HikariCP metrics: pending requests, active connections, idle connections
     * 
     * **H2 Specific Notes**:
     * - H2 embedded mode: Lower pool size needed (5-10) as no network overhead
     * - H2 server mode: Follow standard sizing guidelines
     * - File-based H2: Consider disk I/O limitations when sizing
     * 
     * Current default (10) is suitable for development and small deployments.
     */
    val maxPoolSize: Int = 10,
    /**
     * Minimum number of connections in the HikariCP connection pool.
     * 
     * **Guidelines**:
     * - Keep this low for development (2) to avoid holding unused connections
     * - For production, set to expected baseline load (typically 20-30% of maxPoolSize)
     * - H2 embedded: Can be as low as 1-2 since there's no network overhead
     */
    val minPoolSize: Int = 2,
    val enableLogging: Boolean = false,
    /** Where to save a copy before upgrading a database that already holds data. */
    val backupDirectory: java.nio.file.Path? = null,
    val timeProvider: io.spiralhouse.cycletime.domain.services.TimeProvider =
        io.spiralhouse.cycletime.domain.services.SystemTimeProvider()
)
