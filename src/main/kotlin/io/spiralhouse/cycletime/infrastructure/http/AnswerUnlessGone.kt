package io.spiralhouse.cycletime.infrastructure.http

import kotlinx.io.IOException
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Refusal")

/**
 * For a refusal, which anybody can ask for: a caller who is gone by the time it is written is no
 * failure of the server.
 */
internal suspend fun answerUnlessGone(answer: suspend () -> Unit) {
    try {
        answer()
    } catch (e: IOException) {
        logger.debug("The caller was gone: {}", e.javaClass.simpleName)
    }
}
