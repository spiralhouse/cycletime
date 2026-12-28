package io.spiralhouse.cycletime.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.application.exceptions.IssueNotFoundException
import io.spiralhouse.cycletime.domain.exceptions.IssueNotFoundException as DomainIssueNotFoundException
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import kotlinx.coroutines.CancellationException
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

@Suppress("TooGenericExceptionCaught") // whatever went wrong, a person must get a readable answer
private suspend fun RoutingContext.orErrorPage(body: suspend RoutingContext.() -> Unit) {
    try {
        body()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IssueNotFoundException) {
        // Deleted since the page was shown, or another team's.
        logger.debug("No such issue", e)
        call.respondMissing("issue")
    } catch (e: DomainIssueNotFoundException) {
        logger.debug("No such issue", e)
        call.respondMissing("issue")
    } catch (e: Exception) {
        logger.error("Page failed", e)
        val failed = Page("Something went wrong", call.signedInName) {
            p {
                +"CycleTime could not finish this. Check whether your change was made before you try again. "
                +"The server log has the details."
            }
            p { a(href = "/dashboard") { +"Back to your projects" } }
        }
        call.respondPage(failed, HttpStatusCode.InternalServerError)
    }
}

suspend fun ApplicationCall.respondMissing(what: String) {
    val missing = Page("Not found", signedInName, Section.PROJECTS) {
        p { +"There is no $what here. It may have been deleted, or the address may be wrong." }
        p { a(href = "/dashboard") { +"Back to your projects" } }
    }
    respondPage(missing, HttpStatusCode.NotFound)
}
