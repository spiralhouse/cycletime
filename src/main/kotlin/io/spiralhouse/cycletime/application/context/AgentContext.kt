package io.spiralhouse.cycletime.application.context

import java.security.MessageDigest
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
        ?: coroutineContext[McpSession]?.let { "$PLAIN_SESSION${it.id}" }
        ?: "anonymous"

/*
 * The names claims are held under. A bridge names its own session and says when it ends. A session
 * that only the MCP server knows cannot, so its name carries a mark. On a shared server the name
 * starts with the person's id.
 */
private const val PLAIN_SESSION = "~"

/** Stands for [PLAIN_SESSION] once the server has ended that session itself. */
private const val ENDED_SESSION = "!"

/** The name of a session of [userId]'s: naming another person's gets a session of one's own. */
fun ownedSessionName(userId: String, named: String, plain: Boolean): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(named.toByteArray())
    val mark = if (plain) PLAIN_SESSION else ""
    return "$userId|$mark" + digest.take(16).joinToString("") { "%02x".format(it) }
}

/** The name [person]'s claims are held under in an MCP session that names no session of its own. */
fun plainSessionName(person: Principal, mcpSession: String): String =
    if (person.isLocalOwner) "$PLAIN_SESSION$mcpSession" else ownedSessionName(person.userId, mcpSession, true)

val String.isPlainSessionName: Boolean get() = substringAfter('|').startsWith(PLAIN_SESSION)

val String.isEndedSessionName: Boolean get() = substringAfter('|').startsWith(ENDED_SESSION)

fun endedSessionName(plain: String): String = plain.replaceFirst(PLAIN_SESSION, ENDED_SESSION)

/** Whether the claim [session] is one of the calling agent's own person. False when no agent is calling. */
suspend fun isSessionOfCallingAgentsPerson(session: String): Boolean {
    val request = currentRequestContext()
    if (coroutineContext[McpSession] == null || request?.browserSession == true) return false
    val person = request?.principal
    return if (person == null || person.isLocalOwner) '|' !in session else session.startsWith("${person.userId}|")
}

suspend fun currentWorkspace(): String? = currentRequestContext()?.workspace?.takeIf { it.isNotBlank() }
