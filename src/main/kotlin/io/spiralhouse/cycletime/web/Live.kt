package io.spiralhouse.cycletime.web

import io.ktor.http.HttpStatusCode
import io.ktor.http.ParametersBuilder
import io.ktor.http.ContentType
import io.ktor.http.formUrlEncode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import kotlinx.html.FlowContent
import kotlinx.html.div
import kotlinx.html.hidden
import kotlinx.html.id
import kotlinx.html.p
import kotlinx.html.stream.createHTML
import kotlinx.html.unsafe
import java.security.MessageDigest

private const val VERSION_PARAMETER = "live"

/** True when htmx asked, so only a part of the page is wanted. */
val ApplicationCall.isPartial: Boolean get() = request.header("HX-Request") == "true"

/**
 * The part of a page that keeps itself up to date: the browser asks for it again every few
 * seconds, naming the version it has, and gets an answer only when that is no longer current.
 */
class Live private constructor(private val html: String, private val version: String, private val address: String) {

    fun render(parent: FlowContent) = with(parent) {
        div {
            id = "live"
            attributes["hx-get"] = address
            attributes["hx-trigger"] = "every 5s"
            attributes["hx-swap"] = "outerHTML"
            unsafe { +html }
        }
    }

    suspend fun respondPart(
        call: ApplicationCall,
        status: HttpStatusCode,
        notice: String?,
        more: FlowContent.() -> Unit = {}
    ) {
        if (notice == null && call.request.queryParameters[VERSION_PARAMETER] == version) {
            return call.respond(HttpStatusCode.NoContent)
        }
        val part = createHTML(prettyPrint = false).div { render(this) }.removeSurrounding("<div>", "</div>")
        val message = notice?.let {
            createHTML(prettyPrint = false).div {
                id = "notice"
                attributes["hx-swap-oob"] = "innerHTML"
                notice(it, warn = status != HttpStatusCode.OK, NOTICE_TEXT, more)
            }
        }
        call.pageHeaders()
        call.respondText(part + message.orEmpty(), ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
    }

    companion object {
        /** @param path where the page itself is, when that is not the address of this request */
        fun of(call: ApplicationCall, path: String? = null, content: FlowContent.() -> Unit): Live {
            val html = createHTML(prettyPrint = false).div { content() }.removeSurrounding("<div>", "</div>")
            val version = MessageDigest.getInstance("SHA-256").digest(html.toByteArray())
                .take(8).joinToString("") { "%02x".format(it) }
            val query = ParametersBuilder().apply {
                if (path == null) appendAll(call.request.queryParameters)
                remove(VERSION_PARAMETER)
                append(VERSION_PARAMETER, version)
            }.build()
            return Live(html, version, "${path ?: call.request.path()}?${query.formUrlEncode()}")
        }
    }
}

/** The id of what the notice says, for a field in it to be described by. */
const val NOTICE_TEXT = "notice-text"

/** Where a change made on the page is confirmed or refused, and where a lost connection shows. */
fun FlowContent.messages(notice: String? = null, warn: Boolean = false, more: FlowContent.() -> Unit = {}) {
    div {
        id = "notice"
        attributes["aria-live"] = "polite"
        notice?.let { notice(it, warn, NOTICE_TEXT, more) }
    }
    p("box warn") {
        id = "connection"
        attributes["role"] = "alert"
        hidden = true
    }
}
