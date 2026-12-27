package io.spiralhouse.cycletime.api.configuration

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull
import io.spiralhouse.cycletime.infrastructure.config.RunMode

/**
 * CORS (Cross-Origin Resource Sharing) configuration for the API.
 * 
 * This configuration allows controlled access to the API from web browsers,
 * supporting both development and production environments.
 */
object CorsConfiguration {
    
    /**
     * Install and configure CORS for the application.
     * 
     * @param app The application to configure
     */
    fun install(app: Application) {
        // A local server answers no other origin: any page on another localhost port counts as
        // the same site to the browser, so CORS would hand it the signed-in dashboard.
        val mode = app.securityOrNull?.mode
        if (mode == RunMode.LOCAL) return
        val configured = System.getenv("CORS_ALLOWED_ORIGINS")
        if (mode == RunMode.TEAM && configured == null) return

        app.install(CORS) {
            // Allow specific HTTP methods
            allowMethod(HttpMethod.Options)
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
            allowMethod(HttpMethod.Put)
            allowMethod(HttpMethod.Delete)
            allowMethod(HttpMethod.Patch)
            
            // Allow common headers
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Accept)
            allowHeader(HttpHeaders.AcceptLanguage)
            allowHeader("X-Requested-With")
            
            // Expose headers to clients
            exposeHeader(HttpHeaders.ContentType)
            exposeHeader(HttpHeaders.ContentLength)
            exposeHeader("X-Request-Id")
            
            // Configure allowed origins based on environment
            // Default to development mode unless explicitly set to production
            // This matches the application.conf default of development = true
            val isProduction = mode == RunMode.TEAM ||
                System.getenv("PRODUCTION")?.toBoolean() ?: false ||
                configured != null
            val isDevelopment = !isProduction

            if (isDevelopment) {
                // In development, allow common local development origins
                allowHost("localhost:3000")
                allowHost("localhost:3001")
                allowHost("localhost:5173")
                allowHost("localhost:6274")  // MCP Inspector UI
                allowHost("localhost:8080")
                allowHost("127.0.0.1:3000")
                allowHost("127.0.0.1:3001")
                allowHost("127.0.0.1:5173")
                allowHost("127.0.0.1:6274")  // MCP Inspector UI
                allowHost("127.0.0.1:8080")
            } else {
                // In production, configure specific allowed origins from environment
                val allowedOrigins = System.getenv("CORS_ALLOWED_ORIGINS")
                    ?.split(",")
                    ?.map { it.trim() }
                    ?: listOf()
                    
                if (allowedOrigins.isNotEmpty()) {
                    allowedOrigins.forEach { origin ->
                        val parts = origin.split("://")
                        if (parts.size == 2) {
                            val hostAndPort = parts[1].split(":")
                            if (hostAndPort.size == 2) {
                                allowHost(hostAndPort[0], schemes = listOf(parts[0]))
                            } else {
                                allowHost(parts[1], schemes = listOf(parts[0]))
                            }
                        }
                    }
                } else {
                    // Default: no CORS in production if not configured
                    // This prevents unauthorized access
                }
            }
            
            // Allow credentials to be included in CORS requests
            allowCredentials = true
            
            // Set max age for preflight cache (1 hour)
            maxAgeInSeconds = 3600
        }
    }
}

