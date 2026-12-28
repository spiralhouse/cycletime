package io.spiralhouse.cycletime.integration.edge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.spiralhouse.cycletime.test.utils.testSDKApplication

/**
 * Edge Case and Error Scenario Integration Tests (SDK Migration - SPI-710)
 *
 * Integration tests for edge cases, error handling, and security scenarios.
 * These tests verify server-side error handling that remains relevant with SDK Client.
 *
 * Migration Notes (SPI-710):
 * - Tests migrated from SSETestBase (legacy transport) to testSDKApplication
 * - Tests validate app-level error handling (not SDK Client behavior)
 * - Server must handle malformed JSON, empty bodies, and DoS prevention
 *
 * SPI-783: Removed 15 SDK-obsolete tests that are prevented by SDK type safety.
 * Remaining tests validate infrastructure-level concerns that SDK cannot prevent.
 *
 * Edge Case Requirements:
 * - Handle connection timeouts gracefully
 * - Reject malformed requests properly
 * - Prevent security vulnerabilities
 * - Rate limit to prevent DoS
 * - Recover from errors
 */
class EdgeCaseTest : StringSpec() {
    init {

    "should handle extremely long session IDs" {
        testSDKApplication {
            val response = client.post("/mcp") {
                header("Mcp-Session-Id", "a".repeat(1000))
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","method":"tools/list","id":1}""")
            }

            response.status shouldBe HttpStatusCode.Unauthorized
            response.bodyAsText() shouldContain "Invalid or expired session ID"
        }
    }

    "should handle mixed valid and invalid batch requests" {
        testSDKApplication {
            val response = client.post("/mcp") {
                contentType(ContentType.Application.Json)
                setBody("""[{"jsonrpc":"2.0","method":"tools/list","id":1},{"method":"invalid","id":2}]""")
            }

            response.status shouldBe HttpStatusCode.BadRequest
            response.bodyAsText() shouldContain "Batch requests are not supported"
        }
    }

    "should handle CORS preflight with invalid origin" {
        testSDKApplication {
            val preflight = client.options("/mcp") {
                header("Origin", "http://evil.example")
                header("Access-Control-Request-Method", "POST")
            }
            val call = client.post("/mcp") {
                header("Origin", "http://evil.example")
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","method":"tools/list","id":1}""")
            }

            preflight.headers["Access-Control-Allow-Origin"] shouldBe null
            call.status shouldBe HttpStatusCode.Forbidden
        }
    }

    "should recover from server errors gracefully" {
        testSDKApplication {
            val first = client.post("/mcp") {
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","method":"error_causing_method","id":1}""")
            }
            val next = client.post("/mcp") {
                header("Mcp-Session-Id", first.headers["Mcp-Session-Id"]!!)
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","method":"tools/list","id":2}""")
            }

            first.bodyAsText() shouldContain "-32601"
            next.status shouldBe HttpStatusCode.OK
            next.bodyAsText() shouldContain "session_get_next_task"
        }
    }
    }
}
