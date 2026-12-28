package io.spiralhouse.cycletime

import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.services.BuildInfo
import io.spiralhouse.cycletime.infrastructure.database.DatabaseProvider
import io.spiralhouse.cycletime.infrastructure.database.DefaultDatabaseProvider
import io.spiralhouse.cycletime.infrastructure.database.DatabaseConfig as DbConfig
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedSessionRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import io.spiralhouse.cycletime.infrastructure.logging.ExceptionLogger
import org.jetbrains.exposed.sql.Database
import io.spiralhouse.cycletime.mcp.configureMCP
import io.spiralhouse.cycletime.mcp.integration.MCPIntegrationException
import java.sql.SQLException
import org.jetbrains.exposed.exceptions.ExposedSQLException
import java.io.IOException
import io.spiralhouse.cycletime.mcp.integration.MCPIntegrationService
import io.spiralhouse.cycletime.mcp.integration.MCPServerStatus
import kotlinx.coroutines.launch
import io.spiralhouse.cycletime.infrastructure.di.configureDependencies
import io.spiralhouse.cycletime.infrastructure.metrics.MetricsConfiguration
import io.spiralhouse.cycletime.infrastructure.metrics.MetricsConfiguration.configureMetrics
import io.spiralhouse.cycletime.infrastructure.auth.installDashboardSignIn
import io.spiralhouse.cycletime.infrastructure.auth.installSecurity
import io.spiralhouse.cycletime.infrastructure.http.hideUnreadableBodies
import io.spiralhouse.cycletime.infrastructure.http.installRequestBodyLimit
import io.spiralhouse.cycletime.infrastructure.http.quietWhenCallerLeaves
import io.spiralhouse.cycletime.infrastructure.auth.installTeamMode
import io.spiralhouse.cycletime.infrastructure.auth.security
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.infrastructure.config.RuntimeSettings
import io.spiralhouse.cycletime.infrastructure.database.DatabaseBackups
import io.spiralhouse.cycletime.infrastructure.database.databaseFile
import io.spiralhouse.cycletime.infrastructure.presence.ClientPresence
import io.spiralhouse.cycletime.infrastructure.presence.installClientPresence
import io.spiralhouse.cycletime.api.routes.configureRuntimeRoutes
import io.spiralhouse.cycletime.mcp.sdk.StreamableHttpConfig
import io.spiralhouse.cycletime.settings.LocalData
import io.spiralhouse.cycletime.settings.localData
import io.spiralhouse.cycletime.sync.port.SecretStore
import io.spiralhouse.cycletime.sync.secret.EncryptedFileSecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import io.spiralhouse.cycletime.api.configuration.ApiConfiguration
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.di.*
import io.ktor.server.plugins.di.DI
import io.ktor.server.plugins.swagger.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import io.ktor.http.content.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import io.ktor.serialization.*
import java.nio.charset.Charset

/**
 * Content converter for Server-Sent Events (SSE) responses.
 *
 * This converter allows ContentNegotiation to handle text/event-stream responses
 * by passing through raw byte arrays without serialization. This prevents 406 errors
 * when handlers respond with SSE content type.
 *
 * @see io.spiralhouse.cycletime.mcp.sdk.StreamableHttpHandler.handleGet
 */
private object SSEContentConverter : ContentConverter {
    override suspend fun serialize(
        contentType: ContentType,
        charset: Charset,
        typeInfo: TypeInfo,
        value: Any?
    ): OutgoingContent? {
        // Handle any value type for SSE - convert to bytes
        // This allows ContentNegotiation to recognize we support text/event-stream
        return when (value) {
            is ByteArray -> ByteArrayContent(value, contentType)
            is String -> ByteArrayContent(value.toByteArray(charset), contentType)
            null -> ByteArrayContent(ByteArray(0), contentType)
            else -> ByteArrayContent(value.toString().toByteArray(charset), contentType)
        }
    }

    override suspend fun deserialize(
        charset: Charset,
        typeInfo: TypeInfo,
        content: ByteReadChannel
    ): Any? {
        // SSE is server-to-client only, no deserialization needed
        return null
    }
}

@Serializable
data class HealthResponse(
    val status: String,
    val service: String,
    val version: String,
    val dependencies: Map<String, String>,
    val metrics: Map<String, String>,
    val timestamp: String
)

/**
 * Enhanced health response with component-level details.
 */
@Serializable
data class EnhancedHealthResponse(
    val status: String,
    val service: String,
    val version: String,
    val checks: Map<String, ComponentHealthResponse>,
    val timestamp: String
)

/**
 * Component health status in API response format.
 */
@Serializable
data class ComponentHealthResponse(
    val status: String,
    val message: String,
    val latencyMs: Long? = null,
    val details: Map<String, String> = emptyMap()
)

/**
 * Self-documenting data class for MCP health status.
 * Replaces the generic Pair<Map<String,String>, Map<String,String>> return type.
 */
data class HealthStatus(
    val dependencies: Map<String, String>,
    val metrics: Map<String, String>
)


@Serializable
data class ErrorResponse(
    val status: String,
    val service: String,
    val version: String,
    val error: String,
    val timestamp: String
)

/**
 * Build database configuration from environment variables and application config.
 * Single responsibility: configuration building only.
 */
private fun Application.buildDatabaseConfig(settings: RuntimeSettings): DbConfig {
    val jdbcUrl = environment.config.propertyOrNull("database.url")?.getString()
        ?: settings.jdbcUrl()

    val driver = environment.config.propertyOrNull("database.driver")?.getString()
        ?: System.getProperty("DATABASE_DRIVER")
        ?: System.getenv("DATABASE_DRIVER")
        ?: "org.h2.Driver"

    val enableLogging = environment.config.propertyOrNull("database.logging")?.getString()?.toBoolean()
        ?: System.getProperty("DATABASE_LOGGING")?.toBoolean()
        ?: System.getenv("DATABASE_LOGGING")?.toBoolean()
        ?: false

    val maxPoolSize = environment.config.propertyOrNull("database.maxPoolSize")?.getString()?.toInt()
        ?: System.getProperty("DATABASE_MAX_POOL_SIZE")?.toInt()
        ?: System.getenv("DATABASE_MAX_POOL_SIZE")?.toInt()
        ?: 10

    val minPoolSize = environment.config.propertyOrNull("database.minPoolSize")?.getString()?.toInt()
        ?: System.getProperty("DATABASE_MIN_POOL_SIZE")?.toInt()
        ?: System.getenv("DATABASE_MIN_POOL_SIZE")?.toInt()
        ?: 2

    return DbConfig(
        jdbcUrl = jdbcUrl,
        driver = driver,
        enableLogging = enableLogging,
        maxPoolSize = maxPoolSize,
        minPoolSize = minPoolSize,
        backupDirectory = settings.home.backups
    )
}

/**
 * Build retention configuration from environment variables and application config.
 * Follows same pattern as database config loading.
 * Single responsibility: configuration building only.
 */
private fun Application.buildRetentionConfig(): io.spiralhouse.cycletime.application.config.RetentionConfig {
    val retentionPeriod = environment.config.propertyOrNull("retention.period")?.getString()
        ?: System.getProperty("RETENTION_PERIOD")
        ?: System.getenv("RETENTION_PERIOD")
        ?: "P30D"  // Default: 30 days

    val enableAutoPurge = environment.config.propertyOrNull("retention.enableAutoPurge")?.getString()?.toBoolean()
        ?: System.getProperty("RETENTION_ENABLE_AUTO_PURGE")?.toBoolean()
        ?: System.getenv("RETENTION_ENABLE_AUTO_PURGE")?.toBoolean()
        ?: true  // Default: enabled

    return io.spiralhouse.cycletime.application.config.RetentionConfig(
        retentionPeriod = retentionPeriod,
        enableAutoPurge = enableAutoPurge
    )
}

/**
 * Initialize database connection with timing metrics.
 * Single responsibility: database initialization only.
 */
private fun initializeDatabase(
    config: DbConfig,
    logger: org.slf4j.Logger,
    performanceMetrics: MutableMap<String, Long>
): DefaultDatabaseProvider {
    logger.info("Initializing database with URL: ${config.jdbcUrl}")
    val dbStartTime = System.currentTimeMillis()
    val databaseProvider = DefaultDatabaseProvider(config)
    val dbEndTime = System.currentTimeMillis()
    val dbTime = dbEndTime - dbStartTime
    performanceMetrics["database"] = dbTime
    logger.info("Database initialization completed in ${dbTime}ms")
    return databaseProvider
}

/**
 * Validate database configuration parameters.
 * Single responsibility: validation only (pure function).
 */
private fun validateDatabaseConfig(config: DbConfig) {
    require(config.jdbcUrl.isNotBlank()) {
        "Database URL cannot be blank"
    }

    require(config.jdbcUrl.startsWith("jdbc:")) {
        "Database URL must start with 'jdbc:'. Got: ${config.jdbcUrl}"
    }

    // Driver validation (basic check)
    require(config.driver.isNotBlank()) {
        "Database driver cannot be blank"
    }

    // Validate driver class name format
    require(config.driver.matches(Regex("^[a-zA-Z][a-zA-Z0-9_]*\\.[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*$"))) {
        "Invalid driver class name format: ${config.driver}"
    }

    // Validate pool sizes
    require(config.maxPoolSize > 0) {
        "maxPoolSize must be positive. Got: ${config.maxPoolSize}"
    }
    require(config.minPoolSize >= 0) {
        "minPoolSize cannot be negative. Got: ${config.minPoolSize}"
    }
    require(config.minPoolSize <= config.maxPoolSize) {
        "minPoolSize (${config.minPoolSize}) cannot be greater than maxPoolSize (${config.maxPoolSize})"
    }
}

/** The server as it runs in production, configured from the environment. */
fun Application.module() = module(ServerContext.create(RuntimeSettings.fromEnvironment()))

fun Application.module(context: ServerContext) {
    val logger = LoggerFactory.getLogger("Application")
    val moduleStartTime = System.currentTimeMillis()
    val performanceMetrics = mutableMapOf<String, Long>()

    // The sign-in gate goes first: nothing below may answer before it has run
    quietWhenCallerLeaves() // first, so that it sees what every later step lets through
    installSecurity(context.security)
    // After the gate, so a refused request is never read; before every handler
    installRequestBodyLimit(context.security)
    hideUnreadableBodies()

    // Initialize database provider
    val databaseProvider = configureDatabaseConnection(context.settings, logger, performanceMetrics)

    // Install Ktor features
    configureKtorFeatures(logger, performanceMetrics)

    // Configure OpenAPI documentation generation and Swagger UI
    configureOpenAPI(logger, performanceMetrics)

    // Setup MCP integration (passing the database from provider)
    val mcpIntegrationService = configureMCPIntegration(databaseProvider.getDatabase(), logger, performanceMetrics, databaseProvider)

    // Configure API routes (requires DI to be configured first)
    val timeProvider: TimeProvider by dependencies
    ApiConfiguration.configure(this, timeProvider)

    val backups = DatabaseBackups(context.settings.home.backups, timeProvider)
    configureRuntimeRoutes(backups, databaseProvider.dataSource())
    if (context.settings.mode == RunMode.LOCAL) {
        localData = LocalData(
            folder = context.settings.home.root,
            database = databaseFile(context.settings.jdbcUrl()),
            backupFolder = context.settings.home.backups,
            backups = backups,
            dataSource = databaseProvider.dataSource()
        )
    }
    dependencies {
        provide<SecretStore> { EncryptedFileSecretStore(context.settings.home.root.resolve("sync")) }
    }
    startDailyBackups(context.settings, backups, databaseProvider, logger)

    // Configure routing
    routing {
        configureHealthEndpoint(mcpIntegrationService, logger)

        // SPI-596 Phase 2: Prometheus metrics endpoint
        get("/metrics") {
            val metricsEnabled = System.getenv("METRICS_ENABLED")?.toBoolean() ?: true
            if (!metricsEnabled || !context.security.mayReadMetrics(call)) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }

            call.respond(
                TextContent(
                    MetricsConfiguration.registry.scrape(),
                    ContentType.parse("text/plain; version=0.0.4")
                )
            )
        }

        // Swagger UI over the static specification
        val openApiEnabled = System.getenv("OPENAPI_ENABLED")?.toBoolean() ?:
                            (System.getProperty("openapi.enabled")?.toBoolean() ?: true)

        if (openApiEnabled) {
            try {
                swaggerUI(path = "swagger", swaggerFile = "openapi/documentation.yaml")
                logger.info("OpenAPI documentation available at /swagger")
            } catch (e: Exception) {
                logger.warn("Failed to configure OpenAPI documentation: ${e.message}")
            }
        }

        // MCP Server endpoints. Callers are signed in, so many parallel agents are normal.
        configureMCP(
            StreamableHttpConfig(
                sessionCreationMaxPerWindow =
                    if (context.settings.mode == RunMode.LOCAL) Int.MAX_VALUE else TEAM_SESSIONS_PER_MINUTE
            )
        )
    }

    context.dashboardSignIn?.let { installDashboardSignIn(it) }
    if (context.settings.mode == RunMode.TEAM) installTeamMode(context.security)
    installFeatures()
    if (context.settings.mode == RunMode.LOCAL) {
        val file = context.settings.home.root.resolve("clients.json")
        installClientPresence(ClientPresence(file, timeProvider))
    }

    // Setup graceful shutdown
    configureShutdownHooks(mcpIntegrationService, logger)
    
    // Log final performance summary
    logPerformanceSummary(moduleStartTime, performanceMetrics, mcpIntegrationService, logger)
}

/**
 * Configure database connection with validation and initialization.
 * Orchestrates the database setup using focused single-responsibility functions.
 *
 * @param logger Application logger
 * @param performanceMetrics Map to store timing metrics
 * @return Initialized database provider
 */
private fun Application.configureDatabaseConnection(
    settings: RuntimeSettings,
    logger: org.slf4j.Logger,
    performanceMetrics: MutableMap<String, Long>
): DefaultDatabaseProvider {
    // Build configuration from environment/properties
    val config = buildDatabaseConfig(settings)

    // Validate configuration before attempting database initialization
    try {
        validateDatabaseConfig(config)
        logger.info("Database configuration validated successfully")
    } catch (e: IllegalArgumentException) {
        logger.error("Invalid database configuration: ${e.message}")
        throw e
    }

    // Initialize database provider with timing metrics
    return initializeDatabase(config, logger, performanceMetrics)
}

private const val TEAM_SESSIONS_PER_MINUTE = 120
private const val BACKUP_CHECK_MILLIS = 60L * 60 * 1000

/** A copy of a local database file every day, keeping a week of them. */
private fun Application.startDailyBackups(
    settings: RuntimeSettings,
    backups: DatabaseBackups,
    provider: DefaultDatabaseProvider,
    logger: org.slf4j.Logger
) {
    if (settings.databaseUrl != null && databaseFile(settings.databaseUrl) == null) return
    if (environment.config.propertyOrNull("database.url") != null) return
    launch(Dispatchers.IO) {
        while (isActive) {
            try {
                backups.createDailyIfDue(provider.dataSource())?.let { logger.info("Daily backup: $it") }
            } catch (e: Exception) {
                logger.error("The daily backup failed: ${e.message}", e)
            }
            delay(BACKUP_CHECK_MILLIS)
        }
    }
}

/**
 * Configure Ktor features including content negotiation and SSE.
 *
 * @param logger Application logger
 * @param performanceMetrics Map to store timing metrics
 */
private fun Application.configureKtorFeatures(
    logger: org.slf4j.Logger,
    performanceMetrics: MutableMap<String, Long>
) {
    val featuresStartTime = System.currentTimeMillis()

    install(ContentNegotiation) {
        json(Json {
            prettyPrint = true
            isLenient = true
            ignoreUnknownKeys = true
        })

        // SPI-766: Register text/event-stream for SSE support
        // This prevents ContentNegotiation from returning 406 for SSE responses
        // The converter passes through raw bytes without serialization
        register(ContentType.Text.EventStream, SSEContentConverter)
    }

    install(SSE)

    // SPI-596 Phase 2: Configure Micrometer metrics with Prometheus
    configureMetrics()

    val featuresEndTime = System.currentTimeMillis()
    val featuresTime = featuresEndTime - featuresStartTime
    performanceMetrics["features"] = featuresTime
    logger.info("Ktor features installation completed in ${featuresTime}ms")
}

/**
 * Configure OpenAPI and Swagger UI setup for Ktor 3.3.0.
 * We serve static OpenAPI specifications and Swagger UI.
 *
 * @param logger Application logger
 * @param performanceMetrics Map to store timing metrics
 */
private fun Application.configureOpenAPI(
    logger: org.slf4j.Logger,
    performanceMetrics: MutableMap<String, Long>
) {
    val openApiStartTime = System.currentTimeMillis()

    // Check if OpenAPI is enabled
    val openApiEnabled = System.getenv("OPENAPI_ENABLED")?.toBoolean() ?:
                        (System.getProperty("openapi.enabled")?.toBoolean() ?: true)

    if (openApiEnabled) {
        // Validate OpenAPI specification file exists
        val specificationFile = "openapi/documentation.yaml"
        val resourceStream = this::class.java.classLoader.getResourceAsStream(specificationFile)

        if (resourceStream != null) {
            resourceStream.close()
            logger.info("Configuring OpenAPI documentation serving for Ktor 3.3.0")
            logger.info("OpenAPI specification validated: $specificationFile")
        } else {
            logger.warn("OpenAPI specification file not found: $specificationFile")
            logger.warn("OpenAPI documentation will not be available")
        }
    } else {
        logger.info("OpenAPI documentation disabled by configuration")
    }

    val openApiEndTime = System.currentTimeMillis()
    val openApiTime = openApiEndTime - openApiStartTime
    performanceMetrics["openapi"] = openApiTime
    logger.info("OpenAPI configuration completed in ${openApiTime}ms")
}

/**
 * Configure MCP integration including dependency injection and service startup.
 *
 * @param database Database instance
 * @param logger Application logger
 * @param performanceMetrics Map to store timing metrics
 * @param databaseProvider Database provider for DI
 * @return MCP integration service instance or null if disabled/failed
 */
private fun Application.configureMCPIntegration(
    database: Database,
    logger: org.slf4j.Logger,
    performanceMetrics: MutableMap<String, Long>,
    databaseProvider: DatabaseProvider
): MCPIntegrationService? {
    // Configure DI with explicit database and provider - clean DI pattern
    val diStartTime = System.currentTimeMillis()
    val mcpEnabled = System.getenv("MCP_ENABLED")?.toBoolean() ?: true
    val retentionConfig = buildRetentionConfig()
    val diEndTime = try {
        configureDependencies(
            database = database,
            databaseProvider = databaseProvider,
            timeProvider = null, // Use default SystemTimeProvider
            retentionConfig = retentionConfig,
            includeMCP = mcpEnabled
        )
        val endTime = System.currentTimeMillis()
        val diTime = endTime - diStartTime
        performanceMetrics["di"] = diTime
        logger.info("Dependency injection configuration completed in ${diTime}ms")
        endTime
    } catch (e: IllegalStateException) {
        logger.error("Dependency injection configuration failed: ${e.message}", e)
        throw e // Re-throw DI configuration errors as they indicate critical startup failures
    } catch (e: SQLException) {
        logger.error("Database connection failed during DI setup: ${e.message}", e) 
        throw IllegalStateException("Database initialization failed during startup", e)
    }

    // Initialize MCP integration service for monitoring and lifecycle management
    return if (mcpEnabled) {
        try {
            val mcpService: MCPIntegrationService by dependencies
            
            // Start the optimized MCP integration
            runBlocking {
                mcpService.start()
            }
            
            logger.info("MCP integration service started with optimizations")
            mcpService
        } catch (e: MCPIntegrationException) {
            logger.warn("MCP integration service failed to start: ${e.message}", e)
            null // Continue without MCP - this is not a critical failure
        } catch (e: IllegalStateException) {
            logger.warn("MCP integration unavailable due to configuration issue: ${e.message}", e)
            null // Continue without MCP
        } catch (e: IOException) {
            logger.warn("Network/IO error starting MCP integration: ${e.message}", e)
            null // Continue without MCP - network issue
        }
    } else {
        logger.info("MCP integration disabled by configuration")
        null
    }
}

/**
 * Configure health endpoint with comprehensive system checks.
 *
 * @param mcpIntegrationService MCP service for health reporting (legacy)
 * @param logger Application logger
 */
private fun Route.configureHealthEndpoint(
    mcpIntegrationService: MCPIntegrationService?,
    logger: org.slf4j.Logger
) {
    get("/health") {
        try {
            // Get health check service from DI
            val healthCheckService: io.spiralhouse.cycletime.infrastructure.health.HealthCheckService by application.dependencies
            val alertService: io.spiralhouse.cycletime.infrastructure.alerting.AlertService by application.dependencies

            // Perform health checks
            val systemHealth = healthCheckService.checkSystemHealth()

            // Trigger alerts for any component failures
            systemHealth.checks.forEach { (componentName, componentHealth) ->
                alertService.checkAndAlert(componentName, componentHealth)
            }

            // Anyone may ask whether the server is up; only a signed-in caller learns more
            val signedIn = application.security.authenticate(call) != null
            val checks = if (signedIn) systemHealth.checks else emptyMap()
            val checksResponse = checks.mapValues { (_, health) ->
                ComponentHealthResponse(
                    status = health.status.name.lowercase(),
                    message = health.message,
                    latencyMs = health.latencyMs,
                    details = health.details.mapValues { it.value.toString() }
                )
            }

            val httpStatusCode = when (systemHealth.overallStatus) {
                io.spiralhouse.cycletime.infrastructure.health.HealthStatus.HEALTHY -> HttpStatusCode.OK
                io.spiralhouse.cycletime.infrastructure.health.HealthStatus.DEGRADED -> HttpStatusCode.OK
                io.spiralhouse.cycletime.infrastructure.health.HealthStatus.UNHEALTHY -> HttpStatusCode.ServiceUnavailable
            }

            call.respond(httpStatusCode, EnhancedHealthResponse(
                status = systemHealth.overallStatus.name.lowercase(),
                service = BuildInfo.serviceName,
                version = BuildInfo.version,
                checks = checksResponse,
                timestamp = systemHealth.timestamp.toString()
            ))
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // the caller left; nothing is wrong here
            if (e is ClosedByteChannelException) throw e // the answer had nowhere to go
            logger.error("Health check failed: ${e.message}", e)
            call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse(
                status = "unhealthy",
                service = BuildInfo.serviceName,
                version = BuildInfo.version,
                error = "Health check failed",
                timestamp = System.currentTimeMillis().toString()
            ))
        }
    }
}

/**
 * Configure shutdown hooks for graceful application termination.
 * 
 * @param mcpIntegrationService MCP service to stop gracefully
 * @param logger Application logger
 */
private fun Application.configureShutdownHooks(
    mcpIntegrationService: MCPIntegrationService?,
    logger: org.slf4j.Logger
) {
    monitor.subscribe(ApplicationStopped) {
        logger.info("Application stopping, initiating graceful shutdown...")
        
        // Stop MCP integration service gracefully
        if (mcpIntegrationService != null) {
            runBlocking {
                try {
                    mcpIntegrationService.stop()
                    logger.info("MCP integration service stopped gracefully")
                } catch (e: MCPIntegrationException) {
                    logger.error("MCP integration service shutdown failed: ${e.message}", e)
                } catch (e: IllegalStateException) {
                    logger.error("MCP service not properly initialized for shutdown: ${e.message}")
                } catch (e: InterruptedException) {
                    logger.warn("MCP service shutdown interrupted: ${e.message}")
                    Thread.currentThread().interrupt() // Restore interrupted status
                }
            }
        }
        
        // Close database connection through provider
        // Provider handles test environment detection internally
        try {
            // Access the DatabaseProvider from DI if available
            val databaseProvider: DatabaseProvider by dependencies
            databaseProvider.close()
            logger.info("Database connection closed through provider")
        } catch (e: Exception) {
            // Database provider may not be registered in some test scenarios
            logger.debug("Database provider not available for shutdown: ${e.message}")
        }
        
        logger.info("Application shutdown complete")
    }
}

/**
 * Log performance summary with startup metrics.
 * 
 * @param moduleStartTime Start time of module initialization
 * @param performanceMetrics Map of timing metrics
 * @param mcpIntegrationService MCP service for optimization status
 * @param logger Application logger
 */
private fun logPerformanceSummary(
    moduleStartTime: Long,
    performanceMetrics: Map<String, Long>,
    mcpIntegrationService: MCPIntegrationService?,
    logger: org.slf4j.Logger
) {
    val moduleEndTime = System.currentTimeMillis()
    val totalStartupTime = moduleEndTime - moduleStartTime
    logger.info("CycleTime Kotlin server started successfully in ${totalStartupTime}ms")
    
    // Log startup performance summary
    logger.info("Startup performance breakdown:")
    performanceMetrics["database"]?.let { logger.info("  - Database initialization: ${it}ms") }
    performanceMetrics["features"]?.let { logger.info("  - Ktor features installation: ${it}ms") }
    performanceMetrics["openapi"]?.let { logger.info("  - OpenAPI and Swagger UI configuration: ${it}ms") }
    performanceMetrics["di"]?.let { logger.info("  - Dependency injection setup: ${it}ms") }
    
    if (mcpIntegrationService != null) {
        val status = mcpIntegrationService.getStatus()
        logger.info("  - MCP integration: started (simplified architecture)")
    }
    logger.info("  - Total startup time: ${totalStartupTime}ms")
    
    // Log performance optimization status
    val mcpEnabled = System.getenv("MCP_ENABLED")?.toBoolean() ?: true
    if (mcpEnabled && mcpIntegrationService != null) {
        logger.info("MCP integration running with simplified architecture (monitoring removed for MVP)")
    }
}


