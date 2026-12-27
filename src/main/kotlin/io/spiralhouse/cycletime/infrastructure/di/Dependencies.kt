package io.spiralhouse.cycletime.infrastructure.di

import io.spiralhouse.cycletime.accounts.tenancy.teamTenancy
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedAgentStateRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedAuditLogRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedIssueRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedProjectRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedSessionRepository
import io.spiralhouse.cycletime.accounts.tenancy.TenantScopedWorkflowRepository
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.AuditLogRepository
import io.spiralhouse.cycletime.domain.repositories.SessionRepository
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.ktor.server.application.*
import io.ktor.server.plugins.di.*
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.NextTaskService
import io.spiralhouse.cycletime.application.services.WorkspaceService
import io.spiralhouse.cycletime.application.services.WorkspaceSummaryService
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedAgentStateRepository
import io.spiralhouse.cycletime.application.services.ProjectApplicationService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.application.services.WorkflowApplicationService
import io.spiralhouse.cycletime.application.services.DashboardCache
import io.spiralhouse.cycletime.application.services.DashboardApplicationService
import io.spiralhouse.cycletime.domain.repositories.IssueRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.WorkflowRepository
import io.spiralhouse.cycletime.domain.services.SystemTimeProvider
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedIssueRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedProjectRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedSessionRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedWorkflowRepository
import io.spiralhouse.cycletime.infrastructure.persistence.ExposedUnitOfWork
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.transactions.transaction
import io.spiralhouse.cycletime.infrastructure.database.CoreMigrations
import org.slf4j.LoggerFactory
import io.spiralhouse.cycletime.infrastructure.database.DatabaseProvider
import io.spiralhouse.cycletime.mcp.integration.MCPIntegrationService
import io.spiralhouse.cycletime.mcp.integration.MCPServerConfig
import io.spiralhouse.cycletime.mcp.providers.*
import io.spiralhouse.cycletime.mcp.tools.*
import io.spiralhouse.cycletime.mcp.sdk.MCPSdkServer
import io.spiralhouse.cycletime.mcp.sdk.SDKSessionManager
import io.spiralhouse.cycletime.infrastructure.health.HealthCheckService
import io.spiralhouse.cycletime.infrastructure.alerting.AlertService

/**
 * Dependency injection configuration using Ktor's native DI.
 * Simple, explicit configuration with singleton scope for all services.
 */

/**
 * Helper for standardized error handling in dependency creation.
 */
private inline fun <T> safeCreate(serviceName: String, factory: () -> T): T {
    return try {
        factory()
    } catch (e: Exception) {
        val logger = LoggerFactory.getLogger("DependencyInjection")
        logger.error("Failed to create $serviceName", e)
        throw IllegalStateException("$serviceName initialization failed", e)
    }
}
fun Application.configureDependencies(
    database: Database,
    databaseProvider: DatabaseProvider? = null,
    timeProvider: TimeProvider? = null,
    retentionConfig: io.spiralhouse.cycletime.application.config.RetentionConfig? = null,
    includeMCP: Boolean = true
) {
    val logger = LoggerFactory.getLogger("DependencyInjection")
    val configStartTime = System.currentTimeMillis()

    // Until the migration runner calls this (migration 10).
    transaction(database) { CoreMigrations.run(this) }

    val teamMode = securityOrNull?.mode == RunMode.TEAM

    dependencies {
        // Core dependencies
        provide<TimeProvider> {
            safeCreate("TimeProvider") { timeProvider ?: SystemTimeProvider() }
        }
        provide<Database> { database }
        // Provide DatabaseProvider if supplied (for clean DI pattern)
        if (databaseProvider != null) {
            provide<DatabaseProvider> { databaseProvider }
        }
        provide<ExposedUnitOfWork> {
            safeCreate("ExposedUnitOfWork") { ExposedUnitOfWork(resolve()) }
        }
        
        // Repositories
        provide<ExposedProjectRepository> { 
            safeCreate("ExposedProjectRepository") {
                ExposedProjectRepository(
                    timeProvider = resolve(),
                    database = resolve()
                )
            }
        }
        
        provide<ExposedIssueRepository> { 
            safeCreate("ExposedIssueRepository") {
                ExposedIssueRepository(
                    timeProvider = resolve(),
                    database = resolve()
                )
            }
        }
        
        provide<ExposedSessionRepository> { 
            safeCreate("ExposedSessionRepository") {
                ExposedSessionRepository(
                    timeProvider = resolve(),
                    database = resolve()
                )
            }
        }
        
        provide<ExposedWorkflowRepository> {
            safeCreate("ExposedWorkflowRepository") {
                ExposedWorkflowRepository(
                    timeProvider = resolve(),
                    database = resolve()
                )
            }
        }

        provide<io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository> {
            safeCreate("ExposedAuditLogRepository") {
                io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository(
                    timeProvider = resolve(),
                    database = resolve()
                )
            }
        }

        provide<ExposedAgentStateRepository> {
            ExposedAgentStateRepository(timeProvider = resolve(), database = resolve())
        }

        // Services use these interfaces, never the Exposed classes: on a team server this is
        // where every read and write is confined to the caller's teams.
        provide<ProjectRepository> {
            val all = resolve<ExposedProjectRepository>()
            if (teamMode) TenantScopedProjectRepository(all, teamTenancy(resolve(), resolve())) else all
        }
        provide<IssueRepository> {
            val all = resolve<ExposedIssueRepository>()
            if (teamMode) TenantScopedIssueRepository(all, teamTenancy(resolve(), resolve())) else all
        }
        provide<SessionRepository> {
            val all = resolve<ExposedSessionRepository>()
            if (teamMode) TenantScopedSessionRepository(all, teamTenancy(resolve(), resolve())) else all
        }
        provide<AgentStateRepository> {
            val all = resolve<ExposedAgentStateRepository>()
            if (teamMode) TenantScopedAgentStateRepository(all, teamTenancy(resolve(), resolve())) else all
        }
        provide<AuditLogRepository> {
            val all = resolve<io.spiralhouse.cycletime.infrastructure.persistence.ExposedAuditLogRepository>()
            if (teamMode) TenantScopedAuditLogRepository(all, teamTenancy(resolve(), resolve())) else all
        }
        provide<WorkflowRepository> {
            val all = resolve<ExposedWorkflowRepository>()
            if (teamMode) TenantScopedWorkflowRepository() else all
        }

        // Application Services
        provide<WorkspaceService> {
            WorkspaceService(
                projectRepository = resolve<ProjectRepository>(),
                agentState = resolve<AgentStateRepository>(),
                unitOfWork = resolve<ExposedUnitOfWork>(),
                timeProvider = resolve()
            )
        }

        provide<NextTaskService> {
            NextTaskService(
                issueRepository = resolve<IssueRepository>(),
                agentState = resolve<AgentStateRepository>(),
                unitOfWork = resolve<ExposedUnitOfWork>(),
                timeProvider = resolve()
            )
        }

        provide<WorkspaceSummaryService> {
            WorkspaceSummaryService(workspaces = resolve(), nextTasks = resolve())
        }

        provide<ProjectApplicationService> {
            safeCreate("ProjectApplicationService") {
                ProjectApplicationService(
                    projectRepository = resolve<ProjectRepository>(),
                    issueRepository = resolve<IssueRepository>(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    timeProvider = resolve()
                )
            }
        }
        
        provide<IssueApplicationService> {
            safeCreate("IssueApplicationService") {
                IssueApplicationService(
                    issueRepository = resolve<IssueRepository>(),
                    projectRepository = resolve<ProjectRepository>(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    timeProvider = resolve(),
                    agentState = resolve<AgentStateRepository>()
                )
            }
        }
        
        provide<SessionApplicationService> {
            safeCreate("SessionApplicationService") {
                SessionApplicationService(
                    sessionRepository = resolve<SessionRepository>(),
                    projectRepository = resolve<ProjectRepository>(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    timeProvider = resolve()
                )
            }
        }
        
        provide<WorkflowApplicationService> {
            safeCreate("WorkflowApplicationService") {
                WorkflowApplicationService(
                    workflowRepository = resolve<WorkflowRepository>(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    timeProvider = resolve()
                )
            }
        }

        // Data Retention Services
        provide<io.spiralhouse.cycletime.application.config.RetentionConfig> {
            safeCreate("RetentionConfig") {
                retentionConfig ?: io.spiralhouse.cycletime.application.config.RetentionConfig()
            }
        }

        provide<io.spiralhouse.cycletime.application.services.DataRetentionService> {
            safeCreate("DataRetentionService") {
                io.spiralhouse.cycletime.application.services.DataRetentionService(
                    projectRepository = resolve<ProjectRepository>(),
                    issueRepository = resolve<IssueRepository>(),
                    workflowRepository = resolve<WorkflowRepository>(),
                    auditLogRepository = resolve<AuditLogRepository>(),
                    timeProvider = resolve(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    config = resolve()
                )
            }
        }

        // Dashboard Services
        provide<DashboardCache> {
            safeCreate("DashboardCache") {
                DashboardCache(
                    maxSize = 100,
                    defaultTTL = kotlin.time.Duration.parse("PT5M"), // 5 minutes
                    timeProvider = resolve(),
                    // Cache keys do not name a team, so a team server does not cache.
                    enabled = !teamMode
                )
            }
        }

        provide<DashboardApplicationService> {
            safeCreate("DashboardApplicationService") {
                DashboardApplicationService(
                    projectRepository = resolve<ProjectRepository>(),
                    issueRepository = resolve<IssueRepository>(),
                    unitOfWork = resolve<ExposedUnitOfWork>(),
                    dashboardCache = resolve(),
                    timeProvider = resolve()
                )
            }
        }

        // Health Check and Alerting Services
        provide<HealthCheckService> {
            safeCreate("HealthCheckService") {
                HealthCheckService(
                    databaseProvider = resolve<DatabaseProvider>(),
                    projectService = resolve<ProjectApplicationService>(),
                    sessionService = resolve<SessionApplicationService>()
                )
            }
        }

        provide<AlertService> {
            safeCreate("AlertService") {
                AlertService(
                    logger = LoggerFactory.getLogger(AlertService::class.java)
                )
            }
        }

        // MCP layer
        if (includeMCP) {
            val mcpStartTime = System.currentTimeMillis()
            try {
                configureMCPDependencies()
                val mcpEndTime = System.currentTimeMillis()
                logger.debug("MCP dependencies configured in ${mcpEndTime - mcpStartTime}ms")
            } catch (e: Exception) {
                logger.error("Failed to configure MCP dependencies", e)
                throw IllegalStateException("MCP dependencies initialization failed", e)
            }
        }
    }
    
    val configEndTime = System.currentTimeMillis()
    val totalConfigTime = configEndTime - configStartTime
    logger.debug("Total dependency configuration completed in ${totalConfigTime}ms")

    // Log dependency resolution count (approximation based on configured services)
    val serviceCount = 11 + if (includeMCP) 8 else 0  // Core services + MCP SDK services (SPI-707)
    logger.info("Configured $serviceCount dependency bindings in ${totalConfigTime}ms")
}

private fun DependencyRegistry.configureMCPDependencies() {
    // SDK v0.7.2 Components (SPI-700, SPI-707)
    // Legacy EventBus transport removed - SDK now provides all transport functionality
    provide<MCPServerConfig> { MCPServerConfig() }

    provide<SDKSessionManager> {
        SDKSessionManager(
            sessionService = resolve<SessionApplicationService>()
        )
    }
    provide<MCPSdkServer> {
        val version = System.getProperty("cycletime.version") ?: "unknown"

        // Tool providers (business logic unchanged)
        val toolProviders = listOf(
            resolve<DefaultProjectToolProvider>(),
            resolve<DefaultIssueToolProvider>(),
            resolve<DefaultSessionToolProvider>()
        )

        // Resource providers (business logic unchanged)
        // Cast to full ResourceProvider interface (from mcp.resources package)
        val resourceProviders = listOf(
            resolve<ProjectResourceProvider>() as io.spiralhouse.cycletime.mcp.resources.ResourceProvider,
            resolve<IssueResourceProvider>() as io.spiralhouse.cycletime.mcp.resources.ResourceProvider,
            resolve<SessionResourceProvider>() as io.spiralhouse.cycletime.mcp.resources.ResourceProvider
        )

        MCPSdkServer(
            version = version,
            sessionManager = resolve<SDKSessionManager>(),
            toolProviders = toolProviders,
            resourceProviders = resourceProviders
        )
    }

    // Integration service (simplified facade for SDK server) (SPI-707)
    provide<MCPIntegrationService> {
        MCPIntegrationService(
            sdkServer = resolve<MCPSdkServer>(),
            config = resolve<MCPServerConfig>()
        )
    }

    // Resource Providers
    provide<ProjectResourceProvider> { 
        DefaultProjectResourceProvider(
            projectService = resolve<ProjectApplicationService>()
        )
    }
    
    provide<IssueResourceProvider> { 
        DefaultIssueResourceProvider(
            issueService = resolve<IssueApplicationService>()
        )
    }
    
    provide<SessionResourceProvider> { 
        DefaultSessionResourceProvider(
            sessionService = resolve<SessionApplicationService>()
        )
    }
    
    // Tool Providers

    provide<DefaultProjectToolProvider> {
        DefaultProjectToolProvider(
            projectService = resolve(),
            issueService = resolve(),
            nextTasks = resolve(),
            workspaces = resolve()
        )
    }

    provide<DefaultIssueToolProvider> {
        DefaultIssueToolProvider(issueService = resolve(), nextTasks = resolve(), workspaces = resolve())
    }

    provide<DefaultSessionToolProvider> {
        DefaultSessionToolProvider(nextTasks = resolve(), issueService = resolve(), workspaces = resolve())
    }
}
