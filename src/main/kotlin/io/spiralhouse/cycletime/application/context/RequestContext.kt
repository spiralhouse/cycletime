package io.spiralhouse.cycletime.application.context

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Who is making a request.
 *
 * In local mode there is exactly one principal, [local], which may see everything on this machine.
 * In team mode a principal is always a signed-in user, limited to [teamIds].
 */
data class Principal(
    val userId: String,
    val displayName: String,
    val teamIds: Set<String>,
    val isLocalOwner: Boolean
) {
    companion object {
        const val LOCAL_USER_ID = "local"
        val local = Principal(LOCAL_USER_ID, "Local owner", emptySet(), isLocalOwner = true)
    }
}

/**
 * Facts about the current request, carried as a coroutine context element so services and
 * repositories can read them without every signature changing.
 *
 * @property workspace absolute path of the caller's project folder (git root when there is one)
 * @property clientSession id of the calling agent session, used to tell parallel agents apart
 * @property browserSession signed in by the cookie of a person's browser, not by a token a program holds
 */
data class RequestContext(
    val principal: Principal,
    val workspace: String? = null,
    val clientSession: String? = null,
    val browserSession: Boolean = false
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestContext>
}

/** The current request's context, or null for background work and code that has not set one. */
suspend fun currentRequestContext(): RequestContext? = coroutineContext[RequestContext]
