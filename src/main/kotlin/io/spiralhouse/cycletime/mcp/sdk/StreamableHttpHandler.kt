package io.spiralhouse.cycletime.mcp.sdk

import io.spiralhouse.cycletime.infrastructure.http.parseJsonBody
import io.spiralhouse.cycletime.infrastructure.persistence.DATABASE_BUSY_MESSAGE
import io.spiralhouse.cycletime.infrastructure.persistence.isDatabaseBusy
import io.spiralhouse.cycletime.domain.valueobjects.OneLine
import io.spiralhouse.cycletime.domain.exceptions.RefusedException
import io.ktor.http.*
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.sse.*
import io.ktor.sse.*
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.spiralhouse.cycletime.application.context.McpSession
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.application.exceptions.ApplicationException
import io.spiralhouse.cycletime.domain.exceptions.DomainException
import io.spiralhouse.cycletime.domain.services.BuildInfo
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.metrics.MCPMetrics
import io.spiralhouse.cycletime.mcp.resources.exceptions.ResourceNotFoundException
import io.spiralhouse.cycletime.mcp.tools.ToolHandler
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Streamable HTTP transport handler for MCP protocol.
 *
 * Implements MCP Specification 2025-06-18 Streamable HTTP transport with:
 * - Single endpoint for POST and GET requests
 * - Dual-mode responses (JSON or SSE based on Accept header)
 * - Session management via Mcp-Session-Id header
 * - Origin header validation (security - always enabled)
 * - Protocol version header support (NEW in 2025-06-18)
 * - Batch request rejection (REMOVED in 2025-06-18)
 * - Request size limits (security - prevents DoS attacks)
 *
 * Security Features:
 * - Origin validation (ALWAYS enabled, no bypass)
 * - Request body size limits (default 1MB)
 * - Database-backed session validation
 * - Rate limiting for session creation
 *
 * @property sessionManager Session manager for database-backed session validation
 * @property toolProviders List of tool providers for tools/list delegation (SPI-764)
 * @property resourceProviders List of resource providers for resources/list delegation (SPI-764)
 * @property config Configuration for handler behavior
 */
class StreamableHttpHandler(
    private val sessionManager: SDKSessionManager,
    private val toolProviders: List<io.spiralhouse.cycletime.mcp.tools.ToolProvider> = emptyList(),
    private val resourceProviders: List<io.spiralhouse.cycletime.mcp.resources.ResourceProvider> = emptyList(),
    private val config: StreamableHttpConfig = StreamableHttpConfig(),
    private val onSessionEnd: suspend (String) -> Unit = {}
) {
    private val liveSessions = LiveSessions(config.maxSessionsPerCaller, config.maxSessions)

    /** Ends what [sessionId]'s use pushes over the limits. A local server has none. */
    private suspend fun count(call: ApplicationCall, sessionId: String) {
        val person = call.signedIn?.takeUnless { it.isLocalOwner } ?: return
        liveSessions.used(person.userId, sessionId).forEach { sessionManager.endSession(it) }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(StreamableHttpHandler::class.java)
        private val json = Json {
            prettyPrint = false
            ignoreUnknownKeys = true
        }

        // JSON-RPC and MCP protocol constants
        private const val JSONRPC_VERSION = "2.0"
        private const val METHOD_TOOLS_LIST = "tools/list"
        private const val METHOD_RESOURCES_LIST = "resources/list"
        private const val METHOD_RESOURCES_READ = "resources/read"
        private const val METHOD_PING = "ping"
        private const val METHOD_TEMPLATES_LIST = "resources/templates/list"
        private const val METHOD_INITIALIZE = "initialize"
        private const val METHOD_TOOLS_CALL = "tools/call"
        private const val METHOD_SESSION_END = "notifications/cycletime/session_end"
        private const val SERVER_NAME = "cycletime-ce"

        /** Programs that give an identifier instead of a name. */
        private val PROGRAMS = mapOf("claude-code" to "Claude Code")
        private const val INSTRUCTIONS =
            "CycleTime keeps this project's tasks, their order and dependencies between sessions. " +
                "For what to work on, call session_get_next_task before starting; never guess the order. " +
                "Mark a task done with issue_complete_issue, or blocked with a reason when stuck. " +
                "Keep plans of more than a few steps here as linked tasks, not in a to-do file."
        private const val PROTOCOL_VERSION_CURRENT = "2025-06-18"

        // JSON-RPC error codes (RFC 4627 standard + server-specific)
        // Standard JSON-RPC 2.0 error codes
        private const val ERROR_CODE_METHOD_NOT_FOUND = -32601  // Method not found
        private const val ERROR_CODE_INVALID_PARAMS = -32602    // Invalid method parameter(s)
        private const val ERROR_CODE_INTERNAL_ERROR = -32603    // Internal JSON-RPC error

        // Server-defined error codes (-32000 to -32099 reserved for implementation-defined errors)
        private const val ERROR_CODE_SERVER_ERROR = -32000      // Tool execution failures and server errors
    }

    // Rate limiter for session creation (IP address -> last creation timestamp + count)
    // Security: Prevents session flooding attacks by limiting creation rate per IP
    // Format: Map<IP, Pair<lastResetTime, creationCount>>
    private val sessionCreationLimiter = ConcurrentHashMap<String, Pair<Long, Int>>()

    // Cached tool and resource lists (built once at initialization)
    // Tools and resources don't change during server lifetime, so we cache them
    // Eagerly initialized to avoid lazy evaluation blocking on first request
    private val cachedTools: List<JsonObject>
    private val cachedResources: List<JsonObject>

    init {
        logger.debug("Initializing StreamableHttpHandler caches...")

        // Initialize tools cache (synchronous)
        cachedTools = collectToolsFromProviders().also { tools ->
            logger.info("Cached ${tools.size} tools from ${toolProviders.size} providers")
        }

        // Initialize resources cache (requires runBlocking for suspend function)
        // This happens at startup, not on first request, avoiding event loop blocking
        cachedResources = runBlocking {
            collectResourcesFromProviders().also { resources ->
                logger.info("Cached ${resources.size} resources from ${resourceProviders.size} providers")
            }
        }

        logger.info("StreamableHttpHandler initialized: ${cachedTools.size} tools, ${cachedResources.size} resources")
    }

    /**
     * Collect all tools from registered tool providers.
     * Includes error handling per provider to prevent single provider failure from breaking entire list.
     */
    private fun collectToolsFromProviders(): List<JsonObject> {
        return toolProviders.flatMap { provider ->
            try {
                logger.debug("Collecting tools from provider: ${provider.namespace}")
                val tools = (provider.getTools() + provider.getAsyncTools()).map { tool ->
                    describeTool("${provider.namespace}_${tool.name}", tool)
                }
                logger.debug("Collected ${tools.size} tools from provider: ${provider.namespace}")
                tools
            } catch (e: Exception) {
                logger.error("Failed to collect tools from provider: ${provider.namespace}", e)
                emptyList()
            }
        }
    }

    /** One entry of tools/list. */
    private fun describeTool(name: String, tool: io.spiralhouse.cycletime.mcp.tools.Tool): JsonObject =
        buildJsonObject {
            put("name", name)
            put("description", tool.description)
            put("inputSchema", tool.parametersSchema)
            val hints = tool.hints
            putJsonObject("annotations") {
                tool.title?.let { put("title", it) }
                if (hints.readOnly) put("readOnlyHint", true)
                if (hints.idempotent) put("idempotentHint", true)
                // The protocol's default is "destructive", so say which writes are not.
                if (!hints.readOnly) put("destructiveHint", hints.destructive)
            }
            if (hints.alwaysLoad) putJsonObject("_meta") { put("anthropic/alwaysLoad", true) }
        }

    /**
     * Collect all resources from registered resource providers.
     * Includes error handling per provider to prevent single provider failure from breaking entire list.
     * Note: This is a suspend function because ResourceProvider.listResources() is suspend.
     */
    private suspend fun collectResourcesFromProviders(): List<JsonObject> {
        return resourceProviders.flatMap { provider ->
            try {
                logger.debug("Collecting resources from provider: ${provider.name}")
                val resources = provider.listResources().map { resource ->
                    buildJsonObject {
                        put("uri", resource.uri)
                        put("name", resource.name)
                        put("description", resource.description ?: "")
                        put("mimeType", resource.mimeType)
                    }
                }
                logger.debug("Collected ${resources.size} resources from provider: ${provider.name}")
                resources
            } catch (e: Exception) {
                logger.error("Failed to collect resources from provider: ${provider.name}", e)
                emptyList()
            }
        }
    }

    /**
     * Build a JSON-RPC success response with result.
     */
    private fun buildSuccessResponse(id: JsonElement?, result: JsonObject): JsonObject {
        return buildJsonObject {
            put("jsonrpc", JSONRPC_VERSION)
            if (id != null) put("id", id)
            put("result", result)
        }
    }

    /**
     * Build a JSON-RPC error response.
     */
    private fun buildErrorResponse(id: JsonElement?, code: Int, message: String): JsonObject {
        return buildJsonObject {
            put("jsonrpc", JSONRPC_VERSION)
            if (id != null) put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }
    }

    /**
     * Build tools/list response using cached tools.
     */
    private fun buildToolsListResponse(id: JsonElement?): JsonObject {
        return buildSuccessResponse(id, buildJsonObject {
            put("tools", JsonArray(cachedTools))
        })
    }

    /**
     * Build resources/list response using cached resources.
     */
    private fun buildResourcesListResponse(id: JsonElement?): JsonObject {
        return buildSuccessResponse(id, buildJsonObject {
            put("resources", JsonArray(cachedResources))
        })
    }

    /** The resources whose URI has a parameter, as templates. */
    private fun buildResourceTemplatesResponse(id: JsonElement?): JsonObject {
        val templates = cachedResources.mapNotNull { resource ->
            val fields = resource.jsonObject
            val uri = fields["uri"]?.jsonPrimitive?.content?.takeIf { '{' in it } ?: return@mapNotNull null
            JsonObject(fields - "uri" + ("uriTemplate" to JsonPrimitive(uri)))
        }
        return buildSuccessResponse(id, buildJsonObject {
            put("resourceTemplates", JsonArray(templates))
        })
    }

    /**
     * Build resources/read response by reading resource content from providers.
     *
     * Implements MCP resources/read endpoint following the pattern from SDKResourceAdapter.
     * Extracts URI parameter, finds matching provider, and returns content in MCP format.
     *
     * @param id JSON-RPC request ID
     * @param request Full JSON-RPC request object
     * @return JSON-RPC response with resource contents or error
     */
    private suspend fun buildResourcesReadResponse(id: JsonElement?, request: JsonObject): JsonObject {
        val params = request["params"]?.jsonObject
        val uri = params?.get("uri")?.jsonPrimitive?.content

        if (uri == null) {
            logger.warn("resources/read request missing 'uri' parameter")
            return buildErrorResponse(id, ERROR_CODE_INVALID_PARAMS, "Invalid params: uri is required")
        }

        logger.debug("Reading resource: $uri")

        return try {
            val content = readResourceFromProviders(uri)
            buildSuccessResponse(id, buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("uri", uri)
                        put("mimeType", "application/json")
                        put("text", content)
                    })
                })
            })
        } catch (e: ResourceNotFoundException) {
            logger.warn("Resource not found: $uri")
            buildErrorResponse(id, ERROR_CODE_SERVER_ERROR, "Resource not found: $uri")
        } catch (e: Exception) {
            logger.error("Failed to read resource: $uri", e)
            buildErrorResponse(id, ERROR_CODE_SERVER_ERROR, "Failed to read resource because of an internal error. See the server log")
        }
    }

    /**
     * Read resource content from matching provider.
     *
     * Iterates through registered resource providers to find one that can handle the URI.
     * Providers determine URI matching via their getResource() method.
     *
     * @param uri Resource URI to read (e.g., "cycletime://projects", "cycletime://projects/{id}")
     * @return Resource content as JSON string
     * @throws ResourceNotFoundException if no provider handles the URI
     */
    private suspend fun readResourceFromProviders(uri: String): String {
        resourceProviders.forEach { provider ->
            try {
                val resource = provider.getResource(uri)
                if (resource != null) {
                    logger.debug("Reading resource $uri from provider: ${provider.name}")
                    return provider.readResource(uri)
                }
            } catch (e: IllegalArgumentException) {
                // Provider doesn't support this URI pattern, try next
                logger.trace("Provider ${provider.name} cannot read $uri: ${e.message}")
            }
        }
        throw ResourceNotFoundException(uri)
    }

    /**
     * Remembers what the program at the other end calls itself, if it says so. Only its first tool
     * call writes that down: connecting must neither fail nor wait nor fill the database for a name.
     */
    private suspend fun introduceClient(request: JsonObject, sessionId: String?) {
        val caller = currentRequestContext()?.principal?.userId
        val info = (request["params"] as? JsonObject)?.get("clientInfo") as? JsonObject
        val name = listOf("title", "name").firstNotNullOfOrNull { field ->
            (info?.get(field) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        val shown = name?.let { OneLine.inSentence(PROGRAMS[it] ?: it) }
        if (caller != null && sessionId != null && shown != null) liveSessions.introduce(caller, sessionId, shown)
    }

    /**
     * Build initialize response with server capabilities.
     */
    private fun buildInitializeResponse(id: JsonElement?): JsonObject {
        return buildSuccessResponse(id, buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION_CURRENT)
            put("serverInfo", buildJsonObject {
                put("name", SERVER_NAME)
                put("version", BuildInfo.version)
            })
            // Neither list changes while the server runs, and there are no subscriptions.
            put("capabilities", buildJsonObject {
                put("tools", buildJsonObject {})
                put("resources", buildJsonObject {})
            })
            put("instructions", INSTRUCTIONS)
        })
    }

    /**
     * Runs a tool. An unknown tool or a malformed request is a JSON-RPC error; a tool that
     * could not do what was asked returns a result with isError and a message to act on.
     */
    private suspend fun buildToolsCallResponse(id: JsonElement?, request: JsonObject): JsonObject {
        val params = request["params"] as? JsonObject
        val toolName = (params?.get("name") as? JsonPrimitive)?.contentOrNull
            ?: return buildErrorResponse(id, ERROR_CODE_INVALID_PARAMS, "Invalid params: name is required")
        val arguments = when (val value = params["arguments"]) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> value
            else -> return buildErrorResponse(id, ERROR_CODE_INVALID_PARAMS, "Invalid params: arguments")
        }
        val tool = findTool(toolName)
            ?: return buildErrorResponse(id, ERROR_CODE_METHOD_NOT_FOUND, "Method not found: $toolName")

        logger.debug("Executing tool: $toolName")
        val started = System.currentTimeMillis()
        MCPMetrics.recordToolInvocation(toolName)
        val result = try {
            when (val handler = tool.handler) {
                is ToolHandler.Sync -> handler.handler(arguments)
                is ToolHandler.Async -> handler.handler(arguments)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
        MCPMetrics.recordToolDuration(toolName, System.currentTimeMillis() - started)

        return result.fold(
            onSuccess = { buildSuccessResponse(id, toolResult(it.toString())) },
            onFailure = { error ->
                MCPMetrics.recordToolError(toolName, error::class.simpleName ?: "error")
                logger.info("Tool $toolName refused: ${error.message}")
                buildSuccessResponse(id, toolResult(failureMessage(error), isError = true))
            }
        )
    }

    private fun toolResult(text: String, isError: Boolean = false): JsonObject = buildJsonObject {
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", text)
            }
        }
        if (isError) put("isError", true)
    }

    /** Our own refusals say what to do; anything else must not leak internals. */
    private fun failureMessage(error: Throwable): String = when (error) {
        is ApplicationException, is DomainException, is IllegalArgumentException, is RefusedException ->
            OneLine.clean(error.message ?: "The request was refused")
        else -> if (error.isDatabaseBusy()) {
            logger.warn("Tool gave up, the database was busy")
            DATABASE_BUSY_MESSAGE
        } else {
            logger.error("Tool failed unexpectedly", error)
            "CycleTime could not do that because of an internal error; nothing was changed. See the server log"
        }
    }

    /**
     * Find a tool by name across all registered providers.
     *
     * Tools are registered with format: {namespace}_{tool_name}
     * For example: "project_list_projects", "session_create_session"
     *
     * @param toolName The full tool name including namespace prefix
     * @return The matching Tool or null if not found
     */
    private fun findTool(toolName: String): io.spiralhouse.cycletime.mcp.tools.Tool? {
        toolProviders.forEach { provider ->
            val allTools = provider.getTools() + provider.getAsyncTools()
            allTools.forEach { tool ->
                val fullName = "${provider.namespace}_${tool.name}"
                if (fullName == toolName) {
                    logger.debug("Found tool: $toolName in provider: ${provider.namespace}")
                    return tool
                }
            }
        }
        return null
    }

    /**
     * Handle POST requests to /mcp endpoint.
     *
     * MCP Spec 2025-06-18 Requirements:
     * - Validate MCP-Protocol-Version header (NEW)
     * - Reject batch requests (REMOVED feature)
     * - Parse Accept header for response type
     * - Validate Origin header (security)
     * - Process JSON-RPC request through MCP SDK
     * - Return JSON or SSE response based on content negotiation
     */
    suspend fun handlePost(call: ApplicationCall) {
        val startTime = System.currentTimeMillis()

        try {
            // 1. Security: Validate Origin header
            validateOrigin(call.request.header("Origin"))

            // 2. Protocol Version: Validate MCP-Protocol-Version header (NEW in 2025-06-18)
            val protocolVersion = call.request.header("MCP-Protocol-Version")
            validateProtocolVersion(protocolVersion)

            // 3. Content Negotiation: Parse Accept header
            val acceptHeader = call.request.accept() ?: "application/json"
            logger.debug("Accept header: $acceptHeader")

            // 4. Request Size Validation: Check Content-Length header before reading body
            // Security: Prevent DoS attacks via oversized request bodies
            val contentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
            if (contentLength != null && contentLength > config.maxRequestBodySize) {
                logger.warn("Request body too large: $contentLength bytes (max: ${config.maxRequestBodySize})")
                return call.respond(HttpStatusCode.PayloadTooLarge, mapOf(
                    "error" to "Request body exceeds maximum size of ${config.maxRequestBodySize} bytes"
                ))
            }

            // 5. Request Processing: Parse JSON-RPC message
            val requestBody = call.receiveText()
            logger.debug("Received request body: ${requestBody.length} characters")

            val jsonRpcRequest = parseJsonBody(requestBody, json) ?: run {
                logger.warn("Failed to parse JSON request")
                return call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid JSON"))
            }

            // 5. Batch Request Validation: Reject batch requests (removed in 2025-06-18)
            if (jsonRpcRequest is JsonArray) {
                logger.warn("Batch request rejected (removed in MCP 2025-06-18)")
                return call.respond(HttpStatusCode.BadRequest, mapOf(
                    "error" to "Batch requests are not supported in MCP protocol version 2025-06-18"
                ))
            }

            // Validate JSON-RPC structure
            val jsonRpcObject = jsonRpcRequest.jsonObject
            if (!jsonRpcObject.containsKey("jsonrpc") || !jsonRpcObject.containsKey("method")) {
                logger.warn("Invalid JSON-RPC request: missing required fields")
                return call.respond(HttpStatusCode.BadRequest, mapOf(
                    "error" to "Invalid JSON-RPC request: missing required fields"
                ))
            }

            val method = jsonRpcObject["method"]?.jsonPrimitive?.content
            logger.debug("Received JSON-RPC request: $method")

            // 6. Session Management: Validate existing or create new session
            // Security: Database-backed validation prevents session hijacking
            var sessionId = call.request.header("Mcp-Session-Id")

            if (sessionId != null) {
                // Session ID provided - validate against database
                // Security: Wrap in try-catch to handle invalid UUID formats gracefully
                val session = try {
                    sessionManager.getSessionOrNull(sessionId)
                } catch (e: Exception) {
                    logger.warn("Invalid session ID format rejected: $sessionId (error: ${e.message})")
                    null
                }

                if (session == null && liveSessions.hasEnded(sessionId)) {
                    // 404 tells a client to start a new session; 401 would tell it to sign in again.
                    return call.respond(HttpStatusCode.NotFound, mapOf("error" to "Session has ended"))
                }

                if (session == null) {
                    // Invalid or expired session ID
                    logger.warn("Invalid session ID rejected: $sessionId (method: $method)")
                    return call.respond(HttpStatusCode.Unauthorized, mapOf(
                        "error" to "Invalid or expired session ID",
                        "details" to "Please create a new session"
                    ))
                }
                logger.debug("Validated existing session: $sessionId")
                count(call, sessionId)
            } else {
                // No session ID provided - create new session with rate limiting
                // Security: Rate limiting prevents session flooding attacks
                // Counted per signed-in person: behind a proxy every caller has the proxy's address.
                val clientIp = call.signedIn?.userId ?: call.request.local.remoteHost
                if (!canCreateSession(clientIp)) {
                    logger.warn("Session creation rate limit exceeded for: $clientIp")
                    return call.respond(HttpStatusCode.TooManyRequests, mapOf(
                        "error" to "Too many session creation requests",
                        "details" to "Please wait before creating a new session"
                    ))
                }

                // Create new session in database
                val newSession = sessionManager.getOrCreateSession(UUID.randomUUID().toString())
                sessionId = newSession.sessionKey.value
                recordSessionCreation(clientIp)
                count(call, sessionId)
                logger.info("Created new session: $sessionId (method: $method, caller: $clientIp)")
            }

            // 7. Business Logic: Process through MCP SDK
            val response = try {
                carryOut(call, jsonRpcRequest, sessionId, method) ?: return call.respond(
                    HttpStatusCode.TooManyRequests,
                    mapOf("error" to "Too many calls in progress. Wait for one to finish.")
                )
            } catch (e: Exception) {
                logger.error("Request processing failed: ${e.message}", e)
                return call.respond(HttpStatusCode.InternalServerError, mapOf(
                    "error" to "Internal server error"
                ))
            }

            // A notification gets no reply, only an acknowledgement
            if ("id" !in jsonRpcObject && method?.startsWith("notifications/") == true) {
                return call.respond(HttpStatusCode.Accepted)
            }

            // 8. Response Strategy: Determine based on Accept header
            val responseStrategy = determineResponseStrategy(acceptHeader)

            try {
                when (responseStrategy) {
                    ResponseStrategy.JSON_ONLY -> respondWithJSON(call, response, sessionId, protocolVersion)
                    ResponseStrategy.SSE_STREAM -> respondWithSSE(call, response, sessionId, protocolVersion)
                }
            } catch (e: ClosedByteChannelException) {
                // The connection is closed already, so there is nobody left to answer.
                logger.debug("The caller was gone before POST /mcp was answered")
            }

            val duration = System.currentTimeMillis() - startTime
            logger.debug("POST request processed in ${duration}ms (strategy: $responseStrategy)")

        } catch (e: InvalidOriginException) {
            logger.warn("Origin validation failed: ${e.message}")
            call.respond(HttpStatusCode.Forbidden, mapOf("error" to "Invalid origin"))
        } catch (e: UnsupportedProtocolVersionException) {
            logger.warn("Protocol version validation failed: ${e.message}")
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to e.message))
        } catch (e: UnsupportedContentTypeException) {
            logger.warn("Unsupported Accept header: ${e.message}")
            call.respond(HttpStatusCode.NotAcceptable, mapOf("error" to "Unsupported content type"))
        } catch (e: Exception) {
            rethrowIfCallerLeft(e, "POST")
            logger.error("POST request failed", e)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Internal server error"))
        }
    }

    /** A cancelled request, or an answer with nowhere to go, is no error here. */
    private suspend fun rethrowIfCallerLeft(failure: Exception, method: String) {
        if (currentCoroutineContext().isActive && failure !is ClosedByteChannelException) return
        logger.debug("The caller left before {} /mcp was answered", method)
        throw failure
    }

    private val calls = CallsInProgress(config.maxCallsPerCaller)

    /** Returns when no call is being worked on. */
    suspend fun awaitIdle() = calls.awaitNone()

    /**
     * Carries out a request that has arrived, to its end: MCP says a disconnect is not a cancellation,
     * and a server that stops waits for it. Null: the caller has too many running.
     */
    private suspend fun carryOut(call: ApplicationCall, request: JsonElement, sessionId: String, method: String?) =
        calls.run(limitedCaller(call)) {
            withContext(NonCancellable) {
                withTimeoutOrNull(config.callTimeout) { processRequest(request, sessionId, method) }
                    ?: buildErrorResponse(
                        request.jsonObject["id"],
                        ERROR_CODE_SERVER_ERROR,
                        "The call took longer than ${config.callTimeout} and was stopped. " +
                            "Check whether it took effect before repeating it."
                    )
            }
        }

    /** Whose calls are limited: anybody but the owner of a local server. */
    private fun limitedCaller(call: ApplicationCall): String? {
        val person = call.signedIn ?: return call.request.local.remoteHost
        return person.takeUnless { it.isLocalOwner }?.userId
    }

    /**
     * Handle GET requests to /mcp endpoint.
     * Opens SSE stream for server-initiated messages.
     */
    suspend fun handleGet(call: ApplicationCall) {
        try {
            // 1. Security: Validate Origin header
            validateOrigin(call.request.header("Origin"))

            // 2. Session Validation: Require session ID
            val sessionId = call.request.header("Mcp-Session-Id")
            if (sessionId == null) {
                logger.warn("GET request missing Mcp-Session-Id header")
                // Return JSON error explicitly (ignore Accept header)
                return call.respondText(
                    """{"error":"Missing session ID"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.BadRequest
                )
            }

            // 3. Session Validation: Verify session exists in database
            // Security: Database-backed validation prevents session hijacking
            val session = try {
                sessionManager.getSessionOrNull(sessionId)
            } catch (e: Exception) {
                logger.warn("Invalid session ID format: $sessionId (error: ${e.message})")
                null
            }

            if (session == null) {
                logger.warn("Invalid or expired session ID: $sessionId")
                // Return JSON error explicitly (ignore Accept header)
                return call.respondText(
                    """{"error":"Invalid or expired session","details":"Please create a new session"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.Unauthorized
                )
            }

            logger.info("Opening SSE stream for session: $sessionId")

            // 4. Open SSE stream - use respondOutputStream to keep connection open
            // FIX (SPI-766): respondOutputStream bypasses ContentNegotiation and keeps connection open for SSE
            // Note: ContentNegotiation must be configured to accept text/event-stream
            // (see Application.kt configureKtorFeatures)
            // This is a simplified implementation for stream setup
            // In production, would integrate with server-initiated message queue
            call.response.header("Cache-Control", "no-cache")
            call.response.header("Connection", "keep-alive")
            call.respondOutputStream(contentType = ContentType.Text.EventStream, status = HttpStatusCode.OK) {
                // Write a minimal SSE event to establish connection
                // Format: "data: <message>\n\n"
                write("data: {\"type\":\"connected\",\"sessionId\":\"$sessionId\"}\n\n".toByteArray())
                flush()
                // Connection is now established - in production would keep open for more events
            }
        } catch (e: InvalidOriginException) {
            logger.warn("Origin validation failed: ${e.message}")
            // Return JSON error explicitly (ignore Accept header)
            call.respondText(
                """{"error":"Invalid origin"}""",
                ContentType.Application.Json,
                HttpStatusCode.Forbidden
            )
        } catch (e: Exception) {
            rethrowIfCallerLeft(e, "GET")
            logger.error("GET request failed", e)
            // Return JSON error explicitly (ignore Accept header)
            call.respondText(
                """{"error":"Internal server error"}""",
                ContentType.Application.Json,
                HttpStatusCode.InternalServerError
            )
        }
    }

    /**
     * Validate MCP-Protocol-Version header.
     * NEW in MCP Spec 2025-06-18.
     */
    private fun validateProtocolVersion(version: String?) {
        when (version) {
            "2025-06-18" -> { /* Current version - OK */ }
            "2025-03-26" -> logger.debug("Legacy protocol version 2025-03-26 detected, accepting for backward compatibility")
            null -> logger.debug("Missing MCP-Protocol-Version header, defaulting to legacy behavior")
            else -> throw UnsupportedProtocolVersionException("Unsupported protocol version: $version")
        }
    }

    /**
     * Validate Origin header against whitelist.
     * CRITICAL: Prevents DNS rebinding attacks.
     * Security: Always validates origin (no bypass allowed).
     */
    private fun validateOrigin(origin: String?) {
        if (!isAllowedOrigin(origin)) {
            throw InvalidOriginException("Origin not allowed")
        }
    }

    /**
     * Check if session creation is allowed for given IP address.
     * Security: Rate limiting prevents session flooding attacks.
     *
     * Rate limit: 5 sessions per minute per IP address (configurable).
     * Uses sliding window algorithm with concurrent-safe implementation.
     *
     * @param ipAddress Client IP address
     * @return true if session creation is allowed, false otherwise
     */
    private fun canCreateSession(ipAddress: String): Boolean {
        val now = System.currentTimeMillis()
        val windowMs = config.sessionCreationWindowMs
        val maxCreations = config.sessionCreationMaxPerWindow

        // Get or create rate limit state for this IP
        val (lastResetTime, count) = sessionCreationLimiter.compute(ipAddress) { _, existing ->
            val (prevResetTime, prevCount) = existing ?: Pair(now, 0)

            // Reset window if expired
            if (now - prevResetTime >= windowMs) {
                Pair(now, 0)
            } else {
                Pair(prevResetTime, prevCount)
            }
        } ?: Pair(now, 0)

        // Check if under limit
        return count < maxCreations
    }

    /**
     * Record session creation for rate limiting.
     * Security: Updates rate limiter state after successful session creation.
     *
     * @param ipAddress Client IP address
     */
    private fun recordSessionCreation(ipAddress: String) {
        sessionCreationLimiter.compute(ipAddress) { _, existing ->
            val (resetTime, count) = existing ?: Pair(System.currentTimeMillis(), 0)
            Pair(resetTime, count + 1)
        }
    }

    private fun isAllowedOrigin(origin: String?): Boolean {
        if (origin == null) return config.allowNullOrigin
        return config.allowedOrigins.any { allowed ->
            origin.matches(Regex(allowed))
        }
    }

    /**
     * Process JSON-RPC request through MCP SDK.
     *
     * SPI-764: Delegate to tool/resource providers for tools/list and resources/list.
     * Query providers directly to build MCP-compliant responses.
     *
     * Refactored to use helper methods for clarity and maintainability.
     */
    private suspend fun processRequest(
        jsonRpcRequest: JsonElement,
        sessionId: String?,
        method: String?
    ): JsonElement {
        val requestObj = jsonRpcRequest.jsonObject
        val id = requestObj["id"]

        logger.debug("Processing method: $method")

        // Delegate to appropriate handler based on method
        return when (method) {
            METHOD_PING -> buildSuccessResponse(id, buildJsonObject {})
            METHOD_TOOLS_LIST -> buildToolsListResponse(id)
            METHOD_RESOURCES_LIST -> buildResourcesListResponse(id)
            METHOD_RESOURCES_READ -> buildResourcesReadResponse(id, requestObj)
            METHOD_INITIALIZE -> {
                introduceClient(requestObj, sessionId)
                buildInitializeResponse(id)
            }
            METHOD_TEMPLATES_LIST -> buildResourceTemplatesResponse(id)
            METHOD_TOOLS_CALL -> withContext(McpSession(sessionId ?: "anonymous", liveSessions.program(sessionId))) {
                buildToolsCallResponse(id, requestObj)
            }
            METHOD_SESSION_END -> {
                onSessionEnd(currentRequestContext()?.clientSession ?: sessionId ?: "anonymous")
                buildSuccessResponse(id, buildJsonObject {})
            }
            else -> buildErrorResponse(id, ERROR_CODE_METHOD_NOT_FOUND, "Method not found: $method")
        }
    }

    /**
     * Determine response strategy based on Accept header.
     */
    private fun determineResponseStrategy(acceptHeader: String): ResponseStrategy {
        // Parse Accept header (simple implementation)
        val acceptTypes = acceptHeader.split(",").map { it.trim().split(";")[0].trim() }

        logger.debug("Parsed Accept types: $acceptTypes")

        // Check for supported types
        val supportsJson = acceptTypes.contains("application/json") || acceptTypes.contains("*/*")
        val supportsSSE = acceptTypes.contains("text/event-stream")

        return when {
            supportsSSE && !supportsJson -> ResponseStrategy.SSE_STREAM
            supportsJson || acceptTypes.contains("*/*") -> ResponseStrategy.JSON_ONLY
            else -> throw UnsupportedContentTypeException("Unsupported Accept types: $acceptHeader")
        }
    }

    /**
     * Respond with JSON-only response.
     */
    private suspend fun respondWithJSON(
        call: ApplicationCall,
        response: JsonElement,
        sessionId: String?,
        protocolVersion: String?
    ) {
        call.response.header("Content-Type", "application/json")
        call.response.header("MCP-Protocol-Version", protocolVersion ?: "2025-06-18")
        if (sessionId != null) {
            call.response.header("Mcp-Session-Id", sessionId)
        }
        call.respondText(response.toString(), ContentType.Application.Json)
    }

    /**
     * Respond with SSE stream.
     */
    private suspend fun respondWithSSE(
        call: ApplicationCall,
        response: JsonElement,
        sessionId: String?,
        protocolVersion: String?
    ) {
        call.response.header("MCP-Protocol-Version", protocolVersion ?: "2025-06-18")
        if (sessionId != null) {
            call.response.header("Mcp-Session-Id", sessionId)
        }

        // Respond with SSE format
        call.response.header("Content-Type", "text/event-stream")
        call.response.header("Cache-Control", "no-cache")

        // Format as SSE event
        val sseData = "data: ${response.toString()}\nid: ${UUID.randomUUID()}\n\n"
        call.respondText(sseData, ContentType.Text.EventStream)
    }
}

/**
 * Configuration for StreamableHttpHandler.
 *
 * Security Configuration:
 * - Origin validation: ALWAYS enabled (no bypass option)
 * - Request size limits: Prevent DoS attacks via oversized payloads
 * - Rate limiting: Prevent session flooding attacks
 *
 * @property allowNullOrigin Allow requests with no Origin header (for localhost development)
 * @property allowedOrigins Regex patterns for allowed origins
 * @property maxRequestBodySize Maximum request body size in bytes (default 1MB)
 * @property sessionCreationMaxPerWindow Maximum session creations per time window per IP
 * @property sessionCreationWindowMs Time window for rate limiting in milliseconds (default 60 seconds)
 * @property maxSessionsPerCaller Sessions one signed-in person may hold; see [LiveSessions]
 * @property maxSessions Sessions all signed-in people may hold together
 */
data class StreamableHttpConfig(
    val allowNullOrigin: Boolean = true,  // For localhost development
    val allowedOrigins: List<String> = listOf(
        "http://localhost:.*",
        "https://.*\\.anthropic\\.com"
    ),
    val maxRequestBodySize: Long = 1_000_000,  // 1MB default (prevents DoS)
    val sessionCreationMaxPerWindow: Int = 5,  // Max 5 sessions per window
    val sessionCreationWindowMs: Long = 60_000,  // 60 second window
    val maxSessionsPerCaller: Int = 100,
    val maxSessions: Int = 10_000,
    val maxCallsPerCaller: Int = 32,
    val callTimeout: Duration = 60.seconds
)

/**
 * Response strategy enum.
 */
enum class ResponseStrategy {
    JSON_ONLY,
    SSE_STREAM
}

/**
 * Custom exceptions.
 */
class InvalidOriginException(message: String) : Exception(message)
class UnsupportedProtocolVersionException(message: String) : Exception(message)
class UnsupportedContentTypeException(message: String) : Exception(message)
