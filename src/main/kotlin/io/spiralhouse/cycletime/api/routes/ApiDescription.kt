package io.spiralhouse.cycletime.api.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.withCharset
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** Where the server describes its API, for people and programs that are signed in. */
const val API_DESCRIPTION = "/openapi.yaml"

/** What the answers at removed addresses end with. */
internal const val SEE_API_DESCRIPTION = "See documentation at $API_DESCRIPTION"

/** A text type, so that a browser shows the description instead of saving it. */
private val YAML = ContentType("text", "yaml").withCharset(Charsets.UTF_8)

fun Route.configureApiDescription() {
    val stream = checkNotNull(object {}.javaClass.classLoader.getResourceAsStream("openapi/documentation.yaml")) {
        "openapi/documentation.yaml is missing from the program"
    }
    val description = stream.use { it.readBytes() }
    get(API_DESCRIPTION) {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.respondBytes(description, YAML)
    }
    // Where it used to be
    get("/swagger") { call.respondRedirect(API_DESCRIPTION) }
}
