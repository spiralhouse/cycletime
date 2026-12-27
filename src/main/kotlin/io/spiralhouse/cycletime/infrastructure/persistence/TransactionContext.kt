package io.spiralhouse.cycletime.infrastructure.persistence

import io.spiralhouse.cycletime.application.context.McpSession
import io.spiralhouse.cycletime.application.context.RequestContext
import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Exposed's suspended transaction keeps only the context it is given, so the request's
 * identity has to be handed over or code inside the transaction sees an anonymous caller.
 */
internal suspend fun transactionContext(): CoroutineContext {
    var context: CoroutineContext = Dispatchers.IO
    coroutineContext[RequestContext]?.let { context += it }
    coroutineContext[McpSession]?.let { context += it }
    return context
}
