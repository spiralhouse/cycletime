package io.spiralhouse.cycletime.infrastructure.http

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.pipeline.PipelinePhase
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException

/**
 * CIO cancels a request when its connection is reset, which callers and proxies do at will. Left to
 * Ktor, that cancellation is often logged as an "Unhandled server error", for the answer it then tries
 * to send cannot be sent.
 */
fun Application.quietWhenCallerLeaves() {
    val logger = LoggerFactory.getLogger("CallerLeft")
    // Its own phase, taken before any plugin adds one, so that this stays outside their coroutine scopes.
    val phase = PipelinePhase("CallerLeft")
    insertPhaseBefore(ApplicationCallPipeline.Setup, phase)
    intercept(phase) {
        try {
            proceed()
        } catch (e: CancellationException) {
            // A request that was not cancelled has failed for a reason of its own.
            if (currentCoroutineContext().isActive) throw e
            logger.debug("The caller left before {} {} was answered", call.request.httpMethod.value, call.request.path())
            finish() // else the later steps still run, and fail to answer
        }
    }
}
