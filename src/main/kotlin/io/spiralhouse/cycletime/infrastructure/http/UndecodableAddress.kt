package io.spiralhouse.cycletime.infrastructure.http

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.http.decodeURLQueryComponent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey

private val UndecodableKey = AttributeKey<Unit>("cycletime.undecodable-address")

/** Set for a request refused for its address, whose path and query nothing may then read or write down. */
val ApplicationCall.hasUndecodableAddress: Boolean get() = UndecodableKey in attributes

/**
 * Answers 400 to a path or query with an escape that cannot be decoded, before anything reads it:
 * whatever does fails with an exception that carries the text, sign-in codes included, into the log.
 */
fun Application.refuseUndecodableAddresses() {
    intercept(ApplicationCallPipeline.Setup) {
        val path = call.request.uri.substringBefore('?')
        val query = call.request.uri.substringAfter('?', "")
        val decodable = runCatching {
            path.decodeURLPart()
            query.decodeURLQueryComponent()
        }.isSuccess
        if (!decodable) {
            call.attributes.put(UndecodableKey, Unit)
            call.respondText(
                """{"error":"The address holds an escape that cannot be decoded"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest
            )
            finish()
        }
    }
}
