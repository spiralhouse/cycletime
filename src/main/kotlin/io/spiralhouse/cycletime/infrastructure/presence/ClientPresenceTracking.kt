package io.spiralhouse.cycletime.infrastructure.presence

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.agentSessionHooks
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.metrics.MCPMetrics

const val CLIENT_SESSION_HEADER = "X-CycleTime-Client-Session"
const val CLIENT_PROCESS_HEADER = "X-CycleTime-Client-Process"

private val PresenceKey = AttributeKey<ClientPresence>("cycletime.client-presence")

val Application.clientPresence: ClientPresence? get() = attributes.getOrNull(PresenceKey)

/** Local mode: before serving a signed-in request, free what dead sessions held. */
fun Application.installClientPresence(presence: ClientPresence) {
    attributes.put(PresenceKey, presence)
    val application = this
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.signedIn == null) return@intercept
        val session = call.request.header(CLIENT_SESSION_HEADER)
        val process = call.request.header(CLIENT_PROCESS_HEADER)?.let(ClientProcess::parse)
        // Only the bridge, which signs in with the token, holds sessions under their own name.
        if (session != null && process != null && session == currentRequestContext()?.clientSession) {
            presence.register(session, process)
        }
        val hooks = application.agentSessionHooks ?: return@intercept
        presence.sweep(claimants = hooks::claimants, gone = hooks::interrupted, alive = hooks::stillHere)
        MCPMetrics.setActiveSessions(presence.size)
    }
}
