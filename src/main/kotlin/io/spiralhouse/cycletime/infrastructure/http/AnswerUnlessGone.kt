package io.spiralhouse.cycletime.infrastructure.http

import kotlinx.io.IOException
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Refusal")

/**
 * For a refusal made before the body has been read. If that body has broken framing, Ktor answers it
 * with a 400 of its own and may have closed the response already; that is no failure of the server.
 */
internal suspend fun answerUnlessGone(answer: suspend () -> Unit) {
    try {
        answer()
    } catch (e: IOException) {
        logger.debug("Already answered or gone: {}", e.javaClass.simpleName)
    }
}
