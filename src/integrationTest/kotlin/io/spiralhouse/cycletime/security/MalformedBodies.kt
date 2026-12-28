package io.spiralhouse.cycletime.security

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import org.slf4j.LoggerFactory

const val SECRET = "madeupkey"
const val KEY = "lin_api_${SECRET}0123456789"
private val FORM = ContentType.Application.FormUrlEncoded
private val JSON = ContentType.Application.Json
private val MULTIPART = ContentType.MultiPart.FormData.withParameter("boundary", "edge")
private const val PART = "--edge\r\nContent-Disposition: form-data; name=\"linearKey\"\r\n\r\n$KEY"

val MALFORMED_FORMS = mapOf(
    "a bad escape" to TextContent("linearKey=$KEY%zz", FORM),
    "an escape cut short" to TextContent("linearKey=$KEY%4", FORM),
    "a multipart that ends inside a part" to TextContent(PART, MULTIPART),
    "a multipart without its last line" to TextContent("$PART\r\n--edge", MULTIPART),
    "a multipart without parts" to TextContent("linearKey=$KEY", MULTIPART),
    "a multipart with broken headers" to TextContent("--edge\r\n$KEY\r\n\r\nx\r\n--edge--\r\n", MULTIPART)
)

val MALFORMED_JSON = mapOf(
    "broken JSON" to TextContent("""{"name":"$KEY" oops""", JSON),
    "JSON that ends too early" to TextContent("""{"name":"$KEY""", JSON),
    "JSON of the wrong kind" to TextContent("""["$KEY"]""", JSON),
    "JSON nested too deeply" to nested(100_000)
)

fun nested(depth: Int) = TextContent("""{"linearKey":"$KEY","theme":${"[".repeat(depth)}""", JSON)

/** Everything logged by anyone while [work] runs, from DEBUG up, stack traces and causes included. */
suspend fun logged(work: suspend () -> Unit): List<String> {
    val context = LoggerFactory.getILoggerFactory() as LoggerContext
    val before = context.loggerList.filter { it.level != null }.associateWith { it.level }
    val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val seen = ListAppender<ILoggingEvent>().apply { start() }
    root.addAppender(seen)
    before.keys.forEach { it.level = Level.DEBUG }
    try {
        work()
    } finally {
        before.forEach { (logger: Logger, level) -> logger.level = level }
        root.detachAppender(seen)
    }
    return seen.list.toList().map { event ->
        val trace = event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
        "${event.level} ${event.loggerName} ${event.formattedMessage} $trace"
    }
}

/** Sends every one of [bodies] and expects 400, with the made-up key in neither the answer nor the log. */
suspend fun shouldRefuse(path: String, bodies: Map<String, TextContent>, send: suspend (TextContent) -> HttpResponse) {
    for ((what, body) in bodies) {
        var answer = ""
        var status = HttpStatusCode.OK
        val log = logged {
            val response = send(body)
            status = response.status
            answer = response.bodyAsText()
        }
        withClue("$path, $what: $status ${answer.take(400)}") {
            status shouldBe HttpStatusCode.BadRequest
            answer shouldNotContain SECRET
            log.filter { SECRET in it }.map { it.take(700) }.shouldBeEmpty()
        }
    }
}
