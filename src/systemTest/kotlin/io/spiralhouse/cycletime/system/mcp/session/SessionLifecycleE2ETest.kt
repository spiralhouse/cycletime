package io.spiralhouse.cycletime.system.mcp.session

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.spiralhouse.cycletime.test.utils.testSDKApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Sessions over HTTP: the server starts one for a connection and keeps what that session was offered. */
class SessionLifecycleE2ETest : StringSpec({

    "the first request starts a session, and its id keeps it" {
        testSDKApplication {
            val session = client.openSession()

            val again = client.rpc(session, "ping")

            again.headers["Mcp-Session-Id"] shouldBe session
        }
    }

    "a session is offered the same task until it is done; another session gets the next one" {
        testSDKApplication {
            val first = client.openSession()
            val second = client.openSession()
            val project = client.plan(first, "one", "two")

            client.nextTask(first, project) shouldBe "one"
            client.nextTask(first, project) shouldBe "one"
            client.nextTask(second, project) shouldBe "two"
        }
    }

    "concurrent sessions are each offered a different task" {
        testSDKApplication {
            val sessions = (1..5).map { client.openSession() }
            val project = client.plan(sessions.first(), "a", "b", "c", "d", "e")

            val offered = coroutineScope { sessions.map { async { client.nextTask(it, project) } }.awaitAll() }

            offered.toSet() shouldBe setOf("a", "b", "c", "d", "e")
        }
    }

    "the active sessions resource lists the sessions in use" {
        testSDKApplication {
            val first = client.openSession()
            val second = client.openSession()

            val active = client.rpc(first, "resources/read", """{"uri":"cycletime://sessions/active"}""").result()
            val text = active["contents"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content

            text shouldContain first
            text shouldContain second
        }
    }

    "a session stays usable after a refused call" {
        testSDKApplication {
            val session = client.openSession()

            val refused = client.call(session, "session_get_next_task", """{"project":"NOPE"}""")
            refused["isError"]?.jsonPrimitive?.content shouldBe "true"
            refused.text() shouldContain "NOPE"
            val project = client.plan(session, "still works")

            client.nextTask(session, project) shouldBe "still works"
        }
    }
})

private suspend fun HttpClient.rpc(session: String?, method: String, params: String = "{}"): HttpResponse {
    val response = post("/mcp") {
        header("Content-Type", "application/json")
        session?.let { header("Mcp-Session-Id", it) }
        setBody("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""")
    }
    response.status shouldBe HttpStatusCode.OK
    return response
}

private suspend fun HttpResponse.result(): JsonObject =
    Json.parseToJsonElement(bodyAsText()).jsonObject["result"]!!.jsonObject

private suspend fun HttpClient.openSession(): String =
    rpc(null, "initialize", """{"protocolVersion":"2025-06-18"}""").headers["Mcp-Session-Id"]!!

private suspend fun HttpClient.call(session: String, tool: String, arguments: String): JsonObject =
    rpc(session, "tools/call", """{"name":"$tool","arguments":$arguments}""").result()

private fun JsonObject.text(): String = get("content")!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content

private suspend fun HttpClient.json(session: String, tool: String, arguments: String): JsonObject {
    val result = call(session, tool, arguments)
    result["isError"] shouldBe null
    return Json.parseToJsonElement(result.text()).jsonObject
}

/** A new project with one task per title; returns its key. */
private suspend fun HttpClient.plan(session: String, vararg titles: String): String {
    val key = json(session, "project_create_project", """{"name":"Sessions"}""")["key"]!!.jsonPrimitive.content
    titles.forEach { json(session, "issue_create_issue", """{"project":"$key","title":"$it"}""") }
    return key
}

private suspend fun HttpClient.nextTask(session: String, project: String): String =
    json(session, "session_get_next_task", """{"project":"$project"}""")["task"]!!
        .jsonObject["title"]!!.jsonPrimitive.content
