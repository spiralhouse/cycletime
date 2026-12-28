package io.spiralhouse.cycletime.web

import io.spiralhouse.cycletime.infrastructure.persistence.DATABASE_BUSY_MESSAGE
import io.spiralhouse.cycletime.infrastructure.persistence.isDatabaseBusy
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.application.exceptions.IssueNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException as DomainIssueNotFoundException
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.logging.ExceptionLogger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.html.a
import kotlinx.html.p
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Pages")

/** Whom the header greets on a signed-in page. */
val ApplicationCall.signedInName: String? get() = signedIn?.displayName

/** A GET whose failures are shown as a page rather than as JSON. */
fun Route.getPage(path: String, body: suspend RoutingContext.() -> Unit) = get(path) { orErrorPage(body) }

/** A POST from a form on a page. The sign-in gate has already refused other sites' requests. */
fun Route.postPage(path: String, body: suspend RoutingContext.() -> Unit) = post(path) { orErrorPage(body) }

private suspend fun RoutingContext.orErrorPage(body: suspend RoutingContext.() -> Unit) {
    val failure = failureOf(body) ?: return
    if (call.response.isCommitted) {
        logger.error("Page failed after its answer was sent: {}", ExceptionLogger.outline(failure))
    } else {
        call.respondFailure(failure)
    }
}

@Suppress("TooGenericExceptionCaught") // whatever went wrong, a person must get a readable answer
private suspend fun RoutingContext.failureOf(body: suspend RoutingContext.() -> Unit): Exception? = try {
    body()
    null
} catch (e: Exception) {
    currentCoroutineContext().ensureActive() // nobody is waiting for an answer to a cancelled request
    e
}

private suspend fun ApplicationCall.respondFailure(failure: Exception) {
    when {
        // Deleted since the page was shown, or another team's.
        failure is IssueNotFoundException || failure is DomainIssueNotFoundException -> respondMissing("issue")
        failure is BadRequestException || failure is ContentTransformationException -> {
            logger.debug("Unreadable request: {}", failure.javaClass.simpleName)
            respondProblem(
                HttpStatusCode.BadRequest, "That did not work",
                "The server could not read what was sent. Nothing was changed. Go back, reload the page and try again."
            )
        }
        failure.isDatabaseBusy() -> {
            logger.warn("Page gave up, the database was busy")
            respondProblem(HttpStatusCode.ServiceUnavailable, "CycleTime is busy", "$DATABASE_BUSY_MESSAGE.")
        }
        else -> {
            logger.error("Page failed: {}", ExceptionLogger.outline(failure))
            respondProblem(
                HttpStatusCode.InternalServerError, "Something went wrong",
                "CycleTime could not finish this. Check whether your change was made before you try again. " +
                    "The server log has the details."
            )
        }
    }
}

private suspend fun ApplicationCall.respondProblem(status: HttpStatusCode, title: String, text: String) {
    val problem = Page(title, signedInName) {
        p { +text }
        p { a(href = "/dashboard") { +"Back to your projects" } }
    }
    respondPage(problem, status)
}

suspend fun ApplicationCall.respondMissing(what: String) {
    val missing = Page("Not found", signedInName, Section.PROJECTS) {
        p { +"There is no $what here. It may have been deleted, or the address may be wrong." }
        p { a(href = "/dashboard") { +"Back to your projects" } }
    }
    respondPage(missing, HttpStatusCode.NotFound)
}
