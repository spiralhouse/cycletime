package io.spiralhouse.cycletime.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.spiralhouse.cycletime.infrastructure.auth.securityOrNull
import java.security.MessageDigest

/** The files pages are made of. They ship inside the program, so pages work without a network. */
object Assets {
    class Asset(val bytes: ByteArray, val type: ContentType) {
        val hash: String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .take(HASH_BYTES).joinToString("") { "%02x".format(it) }
    }

    private val files: Map<String, Asset> = mapOf(
        "app.css" to ContentType.Text.CSS,
        "app.js" to ContentType.Text.JavaScript,
        "htmx.min.js" to ContentType.Text.JavaScript,
        "favicon.svg" to ContentType.Image.SVG
    ).mapValues { (name, type) ->
        val stream = checkNotNull(Assets::class.java.classLoader.getResourceAsStream("static/assets/$name")) {
            "$name is missing from the program"
        }
        Asset(stream.use { it.readBytes() }, type)
    }

    operator fun get(name: String): Asset? = files[name]

    /** The address of a file; it changes with the content, so browsers may keep it for ever. */
    fun url(name: String): String = "/assets/$name?v=${files.getValue(name).hash}"

    private const val HASH_BYTES = 8
}

/** Styles, scripts and the icon, plus `/`, for signed-in and signed-out browsers alike. */
fun Application.installWebAssets() {
    securityOrNull?.run {
        allowPublicPrefix("/assets/")
        allowPublic("/favicon.ico")
        allowPublic("/")
    }
    routing {
        get("/assets/{name}") { call.respondAsset(call.parameters["name"].orEmpty()) }
        // Browsers ask for this address by themselves; every current one accepts an SVG here.
        get("/favicon.ico") { call.respondAsset("favicon.svg") }
        // A person typing the address wants the dashboard. Anything else still gets a 404.
        get("/") {
            val accept = call.request.header(HttpHeaders.Accept)
            if (accept == null || "text/html" in accept) {
                call.respondRedirect("/dashboard")
            } else {
                call.respond(HttpStatusCode.NotFound)
            }
        }
    }
}

private suspend fun ApplicationCall.respondAsset(name: String) {
    val asset = Assets[name] ?: return respond(HttpStatusCode.NotFound)
    val etag = "\"${asset.hash}\""
    val current = request.queryParameters["v"] == asset.hash
    response.header(HttpHeaders.CacheControl, if (current) "public, max-age=31536000, immutable" else "no-cache")
    response.header(HttpHeaders.ETag, etag)
    response.header("X-Content-Type-Options", "nosniff")
    if (request.header(HttpHeaders.IfNoneMatch) == etag) return respond(HttpStatusCode.NotModified)
    respondBytes(asset.bytes, asset.type)
}
