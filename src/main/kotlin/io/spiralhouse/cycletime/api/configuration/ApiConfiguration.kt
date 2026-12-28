package io.spiralhouse.cycletime.api.configuration

import org.slf4j.LoggerFactory
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.html.*
import io.spiralhouse.cycletime.api.dto.ApiRootResponse
import io.spiralhouse.cycletime.api.dto.ApiEndpoints
import io.spiralhouse.cycletime.api.middleware.*
import io.spiralhouse.cycletime.api.routes.API_DESCRIPTION
import io.spiralhouse.cycletime.api.routes.configureProjectRoutes
import io.spiralhouse.cycletime.api.routes.configureIssueRoutes
import io.spiralhouse.cycletime.api.routes.configureWorkflowRoutes
import io.spiralhouse.cycletime.dashboard.routes.configureDashboardRoutes
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import io.spiralhouse.cycletime.web.page
import io.spiralhouse.cycletime.web.respondPage

/**
 * Main API configuration module.
 * 
 * This module centralizes all API-related configuration including:
 * - Middleware installation (error handling, CORS, logging)
 * - Route configuration
 * - API versioning setup
 */
object ApiConfiguration {
    
    /**
     * Configure the complete API stack for the application.
     * 
     * @param app The application to configure
     * @param timeProvider The time provider for timestamps
     */
    fun configure(app: Application, timeProvider: TimeProvider) {
        // Install middleware components in the correct order
        configureMiddleware(app, timeProvider)
        
        // Configure API routes
        configureRoutes(app)
    }
    
    /**
     * Install and configure all middleware components.
     *
     * Order matters: error handling should be installed first to catch
     * exceptions from other middleware and routes.
     *
     * @param app The application to configure
     * @param timeProvider The time provider for timestamps
     */
    private fun configureMiddleware(app: Application, timeProvider: TimeProvider) {
        // Error handling must be first to catch exceptions from other components
        ErrorHandler.install(app, timeProvider)

        // API version header for all responses
        app.intercept(ApplicationCallPipeline.Plugins) {
            call.response.headers.append("X-API-Version", "v1")
        }

        // CORS configuration for cross-origin requests
        CorsConfiguration.install(app)

        // Request/response logging and tracing
        RequestLogging.install(app)
    }
    
    /**
     * Configure all API routes.
     *
     * @param app The application to configure
     */
    private fun configureRoutes(app: Application) {
        app.routing {
            // Public routes - no authentication required

            // Public. Local mode has no accounts: the browser is signed in from the command line.
            get("/login") {
                val security = application.securityOrNull
                if (security?.mode == RunMode.TEAM) {
                    call.respondRedirect("/sign-in")
                    return@get
                }
                call.respondPage(page("Sign in") {
                    p { +"To open the dashboard, run this in a terminal and follow the link it prints:" }
                    pre { +"cycletime dashboard" }
                    p("muted") { +"The link works once and only on this computer. You stay signed in for 7 days." }
                })
            }

            // Everything else here needs a sign-in; the gate in Security.kt enforces it.
            // API root endpoint
            get("/api/v1") {
                try {
                    call.respond(HttpStatusCode.OK, ApiRootResponse(
                        version = "v1",
                        service = "CycleTime",
                        description = "CycleTime CE API",
                        endpoints = ApiEndpoints(
                            projects = "/api/v1/projects",
                            workflows = "/api/v1/workflows",
                            issues = "/api/v1/projects/{projectId}/issues"
                        ),
                        documentation = API_DESCRIPTION
                    ))
                } catch (e: Exception) {
                    LoggerFactory.getLogger("ApiConfiguration").error("The API description failed", e)
                    call.respond(HttpStatusCode.InternalServerError, mapOf(
                        "error" to "Internal error",
                        "message" to "An unexpected error occurred"
                    ))
                }
            }

            // OPTIONS handler for all v1 endpoints
            options("/api/v1/{...}") {
                call.response.headers.append("X-API-Version", "v1")
                call.respond(HttpStatusCode.OK)
            }

            // Project management endpoints
            configureProjectRoutes()

            // Issue management endpoints
            configureIssueRoutes()

            // Workflow management endpoints
            configureWorkflowRoutes()

            // Dashboard endpoints
            configureDashboardRoutes()
        }
    }
}
