package io.spiralhouse.cycletime.infrastructure.http

import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.contentType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory

private const val MAX_JSON_DEPTH = 200
private const val INVALID_JSON = "Invalid JSON format"

/**
 * Turns every failure to read a request's body into a [BadRequestException] that repeats nothing of
 * the body. Parsers quote what they could not read, and that may hold a key or a password, which must
 * reach neither the log nor the answer.
 */
fun Application.hideUnreadableBodies() {
    val logger = LoggerFactory.getLogger("RequestBody")
    receivePipeline.intercept(ApplicationReceivePipeline.Before) {
        try {
            // Nothing here sends it, and Ktor takes one that breaks off in the middle for complete.
            if (call.request.contentType().match(ContentType.MultiPart.Any)) {
                throw BadRequestException("Multipart bodies are not accepted")
            }
            proceed()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            currentCoroutineContext().ensureActive()
            // These name only types and sizes.
            if (e is ContentTransformationException || (e is BadRequestException && e.cause == null)) throw e
            logger.debug("Unreadable request body: {}", e.causes().joinToString(" < ") { it.javaClass.simpleName })
            throw BadRequestException(explain(e))
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun explain(failure: Exception): String {
    val missing = failure.causes().filterIsInstance<MissingFieldException>().firstOrNull()
    return when {
        missing != null -> "$INVALID_JSON: missing ${missing.missingFields.joinToString(", ")}"
        failure.causes().any { it is SerializationException } -> INVALID_JSON
        else -> "Failed to convert request body"
    }
}

private fun Throwable.causes(): List<Throwable> = generateSequence(this) { it.cause }.take(MAX_CAUSES).toList()

private const val MAX_CAUSES = 10

/** Parses [text], or returns null. Refuses nesting so deep that the parser would run out of stack. */
@Suppress("SwallowedException") // its message quotes the input
fun parseJsonBody(text: String, json: Json = Json): JsonElement? = try {
    if (isTooDeep(text)) null else json.parseToJsonElement(text)
} catch (e: SerializationException) {
    null
}

private fun isTooDeep(text: String): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        when {
            escaped -> escaped = false
            inString -> if (c == '\\') escaped = true else inString = c != '"'
            c == '"' -> inString = true
            c == '[' || c == '{' -> depth++
            c == ']' || c == '}' -> depth--
        }
        if (depth > MAX_JSON_DEPTH) return true
    }
    return false
}
