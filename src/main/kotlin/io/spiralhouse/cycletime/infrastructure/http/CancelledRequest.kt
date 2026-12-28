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
 * A server that stops cancels the requests it has not answered yet. Left to Ktor, such a cancellation
 * is logged as an "Unhandled server error", for the answer it then tries to send cannot be sent.
 */
fun Application.quietWhenCancelled() {
    val logger = LoggerFactory.getLogger("CancelledRequest")
    // Its own phase, taken before any plugin adds one, so that this stays outside their coroutine scopes.
    val phase = PipelinePhase("CancelledRequest")
    insertPhaseBefore(ApplicationCallPipeline.Setup, phase)
    intercept(phase) {
        try {
            proceed()
        } catch (e: CancellationException) {
            // A request that was not cancelled has failed for a reason of its own.
            if (currentCoroutineContext().isActive) throw e
            logger.debug("{} {} was cancelled before it was answered", call.request.httpMethod.value, call.request.path())
            finish() // else the later steps still run, and fail to answer
        }
    }
}
