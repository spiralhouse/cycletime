package io.spiralhouse.cycletime.web

import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull
import io.spiralhouse.cycletime.infrastructure.auth.signedIn
import io.spiralhouse.cycletime.infrastructure.config.RunMode
import kotlinx.html.BODY
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.classes
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.hiddenInput
import kotlinx.html.html
import kotlinx.html.id
import kotlinx.html.lang
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.ol
import kotlinx.html.p
import kotlinx.html.script
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.title

const val CSRF_FIELD = "csrf"
const val THEME_COOKIE = "ct_theme"
private const val YEAR_SECONDS = 365 * 24 * 60 * 60

/** The parts of the site the header links to. */
enum class Section(val label: String, val path: String, val teamOnly: Boolean = false) {
    PROJECTS("Projects", "/dashboard"),
    SETTINGS("Settings", "/dashboard/settings"),
    ACCOUNT("Teams and account", "/account", teamOnly = true)
}

class Crumb(val label: String, val path: String)

/**
 * One page of the site. [respondPage] puts the shared frame around [content].
 *
 * @property signedInAs whom to greet; without it the header has no navigation
 * @property wide use the whole window instead of a reading width
 * @property scripted load htmx and app.js; everything must still work without them
 */
class Page(
    val heading: String,
    val signedInAs: String? = null,
    val section: Section? = null,
    val breadcrumb: List<Crumb> = emptyList(),
    val wide: Boolean = false,
    val scripted: Boolean = false,
    val content: FlowContent.() -> Unit
)

fun page(heading: String, signedInAs: String? = null, content: FlowContent.() -> Unit): Page =
    Page(heading, signedInAs, content = content)

/** Looks up the theme a signed-in user chose. */
fun interface SavedTheme {
    suspend fun of(principal: Principal): Theme
}

private val SavedThemeKey = AttributeKey<SavedTheme>("cycletime.saved-theme")

/** Set by the settings feature. */
var Application.savedTheme: SavedTheme?
    get() = attributes.getOrNull(SavedThemeKey)
    set(value) {
        if (value == null) attributes.remove(SavedThemeKey) else attributes.put(SavedThemeKey, value)
    }

/**
 * The theme for this response: the signed-in user's, or the one this browser last showed. The
 * browser is told, so that the pages it shows signed out look the same.
 */
private suspend fun ApplicationCall.theme(): Theme {
    val remembered = Theme.parse(request.cookies[THEME_COOKIE])
    val chosen = signedIn?.let { application.savedTheme?.of(it) } ?: return remembered ?: Theme.SYSTEM
    if (chosen != (remembered ?: Theme.SYSTEM)) {
        response.cookies.append(
            Cookie(
                THEME_COOKIE, chosen.value, maxAge = YEAR_SECONDS, path = "/",
                httpOnly = true, extensions = mapOf("SameSite" to "Lax")
            )
        )
    }
    return chosen
}

/**
 * Responds with a page that no one may frame or cache. [formRedirect] is an extra origin a form on
 * the page may end up on after the server redirects (the consent page's return to the agent).
 */
suspend fun ApplicationCall.respondPage(
    page: Page,
    status: HttpStatusCode = HttpStatusCode.OK,
    formRedirect: String? = null
) {
    val theme = theme()
    pageHeaders(formRedirect)
    val teamMode = application.securityOrNull?.mode == RunMode.TEAM
    respondText(render(page, theme, teamMode), ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}

/** The security headers of every HTML response. */
fun ApplicationCall.pageHeaders(formRedirect: String? = null) {
    val formAction = listOfNotNull("'self'", formRedirect).joinToString(" ")
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'self'; script-src 'self'; img-src 'self'; connect-src 'self'; " +
            "form-action $formAction; frame-ancestors 'none'; base-uri 'none'"
    )
    response.header("X-Frame-Options", "DENY")
    response.header("X-Content-Type-Options", "nosniff")
    // Not no-referrer: that makes browsers send "Origin: null", which the sign-in gate refuses.
    response.header("Referrer-Policy", "same-origin")
    response.header(HttpHeaders.CacheControl, "no-store")
}

internal fun render(page: Page, theme: Theme, teamMode: Boolean): String =
    "<!DOCTYPE html>\n" + createHTML(prettyPrint = false).html {
        lang = "en"
        attributes["data-theme"] = theme.value
        documentHead(page, theme)
        body {
            a(href = "#main", classes = "skip") { +"Skip to content" }
            siteHeader(page, teamMode)
            main {
                id = "main"
                if (page.wide) classes = setOf("wide")
                if (page.breadcrumb.isNotEmpty()) breadcrumb(page.breadcrumb)
                h1 { +page.heading }
                page.content(this)
            }
        }
    }

private fun HTML.documentHead(page: Page, theme: Theme) = head {
    meta(charset = "UTF-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    meta(name = "color-scheme", content = if (theme == Theme.SYSTEM) "light dark" else theme.value)
    title { +"${page.heading} - CycleTime" }
    link(rel = "icon", href = Assets.url("favicon.svg"), type = "image/svg+xml")
    link(rel = "stylesheet", href = Assets.url("app.css"))
    if (page.scripted) {
        meta(name = "htmx-config", content = HTMX_CONFIG)
        script(src = Assets.url("htmx.min.js")) { defer = true }
        script(src = Assets.url("app.js")) { defer = true }
    }
}

private fun BODY.siteHeader(page: Page, teamMode: Boolean) = header("site") {
    a(href = if (page.signedInAs != null) "/dashboard" else "/", classes = "brand") { +"CycleTime" }
    if (page.signedInAs != null) {
        nav {
            attributes["aria-label"] = "Main"
            Section.entries.filter { teamMode || !it.teamOnly }.forEach {
                a(href = it.path) {
                    if (it == page.section) attributes["aria-current"] = "page"
                    +it.label
                }
            }
        }
        if (teamMode) span("muted who") { +"Signed in as ${page.signedInAs}" }
    }
}

private fun FlowContent.breadcrumb(crumbs: List<Crumb>) = nav("crumbs") {
    attributes["aria-label"] = "Breadcrumb"
    ol {
        crumbs.forEach { li { a(href = it.path) { +it.label } } }
    }
}

fun FORM.csrf(token: String) = hiddenInput(name = CSRF_FIELD) { value = token }

/** A message about what just happened. A warning is announced at once. */
fun FlowContent.notice(text: String, warn: Boolean = false, textId: String? = null, more: FlowContent.() -> Unit = {}) {
    div(if (warn) "box warn" else "box") {
        attributes["role"] = if (warn) "alert" else "status"
        p {
            textId?.let { id = it }
            +text
        }
        more()
    }
}

// No eval and no injected styles, which the content security policy forbids. A refused change (409)
// carries the page as it really is, so it is shown.
private const val HTMX_CONFIG = """{"allowEval":false,"allowScriptTags":false,"includeIndicatorStyles":false,""" +
    """"historyEnabled":false,"selfRequestsOnly":true,"responseHandling":[{"code":"204","swap":false},""" +
    """{"code":"[23]..","swap":true},{"code":"409","swap":true},{"code":"...","swap":false,"error":true}]}"""
