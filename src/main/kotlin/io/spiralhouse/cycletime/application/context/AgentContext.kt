package io.spiralhouse.cycletime.application.context

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * The MCP transport session of the current request, set by the /mcp handler.
 *
 * @property program what the client called itself when it connected, safe to print inside a sentence
 */
class McpSession(val id: String, val program: String? = null) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpSession>
}

/**
 * Who holds claims for the current request: the bridge's client session when it sends one,
 * otherwise the MCP session.
 */
suspend fun currentCaller(): String =
    currentRequestContext()?.clientSession?.takeIf { it.isNotBlank() }
        ?: coroutineContext[McpSession]?.id
        ?: "anonymous"

suspend fun currentWorkspace(): String? = currentRequestContext()?.workspace?.takeIf { it.isNotBlank() }
