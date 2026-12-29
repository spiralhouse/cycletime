package io.spiralhouse.cycletime.api.middleware

import io.ktor.server.application.*
import io.ktor.server.plugins.callid.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.request.*
import io.spiralhouse.cycletime.infrastructure.http.hasUndecodableAddress
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.util.UUID

/**
 * Request/Response logging configuration for monitoring and debugging.
 * 
 * This configuration provides:
 * - Unique request IDs for tracing
 * - Structured logging of requests and responses
 * - Performance metrics (request duration)
 * - Filtering to avoid logging health checks
 */
object RequestLogging {
    private val logger = LoggerFactory.getLogger("HTTP")
    private val SECRET_PARAMETERS = setOf("code", "state", "token", "return_to")
    private val INVITE_PATH = Regex("(/invite/)[^/]+")

    /** An invitation's code is part of its path. */
    fun redactPath(path: String): String = INVITE_PATH.replace(path, "$1***")

    fun redactParameters(parameters: Set<Map.Entry<String, List<String>>>): String =
        parameters.joinToString(prefix = "[", postfix = "]") { (name, values) ->
            "$name=" + if (name.lowercase() in SECRET_PARAMETERS) "***" else values.joinToString(",")
        }
    
    /**
     * Install request logging plugins in the application.
     * 
     * @param app The application to configure
     */
    fun install(app: Application) {
        // Install CallId feature for request tracing
        app.install(CallId) {
            // Generate unique ID for each request
            generate { UUID.randomUUID().toString() }
            
            // Also accept X-Request-Id header if provided
            header("X-Request-Id")
            
            // Include call ID in response headers
            reply { call, callId ->
                call.response.headers.append("X-Request-Id", callId)
            }
        }
        
        // Install CallLogging for structured request/response logging
        app.install(CallLogging) {
            level = Level.INFO  // Can be configured based on environment
            
            // Include call ID in MDC for all log messages during request
            callIdMdc("request-id")
            
            // Health checks and open dashboard pages asking for news every few seconds are noise
            filter { call ->
                !call.hasUndecodableAddress &&
                    call.request.queryParameters["live"] == null &&
                    !call.request.path().startsWith("/health") &&
                    !call.request.path().startsWith("/metrics")
            }
            
            // Custom format for log messages
            format { call ->
                val status = call.response.status()
                val method = call.request.httpMethod.value
                val path = call.request.path()
                val callId = call.callId
                
                buildString {
                    append("[$callId] ")
                    append("$method ${redactPath(path)} ")
                    append("-> ${status?.value ?: "???"} ")
                    
                    // In development, also log query parameters
                    // Include query parameters if not empty
                    if (call.request.queryParameters.entries().isNotEmpty()) {
                        append(" params=${redactParameters(call.request.queryParameters.entries())}")
                    }
                }
            }
        }
    }
}


