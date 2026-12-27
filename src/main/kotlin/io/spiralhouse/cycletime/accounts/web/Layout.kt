package io.spiralhouse.cycletime.accounts.web

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.HTML
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.div
import kotlinx.html.h1
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.hiddenInput
import kotlinx.html.html
import kotlinx.html.lang
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import kotlinx.html.title
import kotlinx.html.unsafe

const val CSRF_FIELD = "csrf"

private val CSS = """
    :root { color-scheme: light dark; --bg:#fff; --fg:#14171a; --muted:#545b63; --line:#c9ced4;
            --accent:#0b57d0; --on-accent:#fff; --danger:#b3261e; --box:#f4f6f8; }
    @media (prefers-color-scheme: dark) {
      :root { --bg:#111416; --fg:#e8eaed; --muted:#a9b1ba; --line:#3a4148;
              --accent:#8ab4f8; --on-accent:#0b1b33; --danger:#f2b8b5; --box:#1b2024; } }
    body { font: 16px/1.5 system-ui, sans-serif; background: var(--bg); color: var(--fg); margin: 0; }
    main, header { max-width: 46rem; margin: 0 auto; padding: 1rem; }
    header nav { display: flex; gap: 1rem; flex-wrap: wrap; border-bottom: 1px solid var(--line); padding-bottom: .5rem; }
    a { color: var(--accent); }
    h1 { font-size: 1.5rem; } h2 { font-size: 1.15rem; margin-top: 2rem; }
    table { border-collapse: collapse; width: 100%; } th, td { text-align: left; padding: .4rem .6rem .4rem 0;
      border-bottom: 1px solid var(--line); vertical-align: middle; }
    input, select, button { font: inherit; color: inherit; background: var(--bg); border: 1px solid var(--line);
      border-radius: 6px; padding: .4rem .7rem; }
    button, a.button { background: var(--accent); color: var(--on-accent); border-color: var(--accent); cursor: pointer;
      display: inline-block; border-radius: 6px; padding: .4rem .9rem; text-decoration: none; }
    button.quiet { background: var(--bg); color: var(--fg); border-color: var(--line); }
    button.danger { background: var(--bg); color: var(--danger); border-color: var(--danger); }
    :focus-visible { outline: 3px solid var(--accent); outline-offset: 2px; }
    form.inline { display: inline; } label { display: block; margin: .6rem 0 .2rem; }
    .box { background: var(--box); border: 1px solid var(--line); border-radius: 8px; padding: .8rem 1rem; margin: 1rem 0; }
    .secret { font-family: ui-monospace, monospace; word-break: break-all; user-select: all; }
    .muted { color: var(--muted); } .warn { border-color: var(--danger); }
""".trimIndent()

/** A complete page. Pages have no scripts, so the content security policy allows none. */
fun page(heading: String, signedInAs: String? = null, content: FlowContent.() -> Unit): String =
    "<!DOCTYPE html>\n" + createHTML().html {
        lang = "en"
        documentHead(heading)
        body {
            if (signedInAs != null) {
                header {
                    nav {
                        attributes["aria-label"] = "Account"
                        a(href = "/account") { +"Teams and account" }
                        span("muted") { +"Signed in as $signedInAs" }
                    }
                }
            }
            main {
                h1 { +heading }
                content()
            }
        }
    }

private fun HTML.documentHead(heading: String) = head {
    meta(charset = "UTF-8")
    meta(name = "viewport", content = "width=device-width, initial-scale=1")
    meta(name = "referrer", content = "no-referrer")
    title { +"$heading - CycleTime" }
    style { unsafe { +CSS } }
}

fun FORM.csrf(token: String) = hiddenInput(name = CSRF_FIELD) { value = token }

fun FlowContent.notice(text: String, warn: Boolean = false) {
    div(if (warn) "box warn" else "box") {
        attributes["role"] = "status"
        p { +text }
    }
}

/**
 * Responds with a page that no one may frame or cache. [formRedirect] is an extra origin a form on
 * the page may end up on after the server redirects (the consent page's return to the agent).
 */
suspend fun ApplicationCall.respondPage(
    html: String,
    status: HttpStatusCode = HttpStatusCode.OK,
    formRedirect: String? = null
) {
    val formAction = listOfNotNull("'self'", formRedirect).joinToString(" ")
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; style-src 'unsafe-inline'; form-action $formAction; " +
            "frame-ancestors 'none'; base-uri 'none'"
    )
    response.header("X-Frame-Options", "DENY")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("Cache-Control", "no-store")
    respondText(html, ContentType.Text.Html, status)
}
