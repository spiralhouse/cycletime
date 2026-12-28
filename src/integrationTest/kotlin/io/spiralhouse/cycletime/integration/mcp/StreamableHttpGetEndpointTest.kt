package io.spiralhouse.cycletime.integration.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.spiralhouse.cycletime.test.utils.testSDKApplication

/**
 * The server has nothing to send on its own, so it offers no stream at GET /mcp. The specification's
 * answer for that is 405, which a client takes as final.
 */
class StreamableHttpGetEndpointTest : StringSpec({

    "GET /mcp answers 405 and says what is allowed, with a session, an unknown one or none" {
        testSDKApplication {
            val session = client.post("/mcp") {
                header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
            }.headers["Mcp-Session-Id"]!!

            listOf(session, "00000000-0000-0000-0000-000000000001", null).forEach { named ->
                val answer = client.get("/mcp") {
                    header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
                    named?.let { header("Mcp-Session-Id", it) }
                }
                answer.status shouldBe HttpStatusCode.MethodNotAllowed
                answer.headers[HttpHeaders.Allow] shouldBe "POST"
            }
        }
    }

})
