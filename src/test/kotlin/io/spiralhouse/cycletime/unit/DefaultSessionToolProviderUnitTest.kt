package io.spiralhouse.cycletime.unit

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import io.spiralhouse.cycletime.application.services.IssueApplicationService
import io.spiralhouse.cycletime.application.services.SessionApplicationService
import io.spiralhouse.cycletime.application.commands.CreateSessionCommand
import io.spiralhouse.cycletime.application.dto.*
import io.spiralhouse.cycletime.mcp.tools.DefaultSessionToolProvider
import io.spiralhouse.cycletime.mcp.tools.ToolHandler
import io.spiralhouse.cycletime.domain.valueobjects.*
import io.spiralhouse.cycletime.domain.entities.SessionContext
import kotlinx.datetime.Clock
import java.util.UUID

/**
 * Unit tests for DefaultSessionToolProvider following TDD principles.
 * 
 * Tests verify:
 * - Tool registration and discovery (6 expected tools)
 * - MCP response formatting with content array structure
 * - Session handling functionality
 * - Service integration with proper error handling
 * - Parameter validation and error cases
 * - Task retrieval features
 */
class DefaultSessionToolProviderUnitTest : StringSpec({

    lateinit var mockSessionService: SessionApplicationService
    lateinit var mockIssueService: IssueApplicationService
    lateinit var toolProvider: DefaultSessionToolProvider

    beforeEach {
        mockSessionService = mockk(relaxed = true)
        mockIssueService = mockk()
        toolProvider = DefaultSessionToolProvider(mockSessionService, mockIssueService)
    }

    // TDD Cycle 1: Tool Registration Tests
    "should provide correct namespace" {
        toolProvider.namespace shouldBe "session"
    }

    "should register 6 async tools correctly" {
        val asyncTools = toolProvider.getAsyncTools()
        asyncTools shouldHaveSize 6
        
        val toolNames = asyncTools.map { it.name }
        toolNames shouldContain "create_session"
        toolNames shouldContain "list_active_sessions"  
        toolNames shouldContain "get_session"
        toolNames shouldContain "get_next_task"
        toolNames shouldContain "get_active_session"
        toolNames shouldContain "list_sessions"
    }

    "should provide empty synchronous tools" {
        val syncTools = toolProvider.getTools()
        syncTools shouldHaveSize 0
    }

    // TDD Cycle 2: Raw Data Response Format Tests (SPI-664)
    "create_session should return raw session creation response JSON" {
        runTest {
            val sessionKey = "12345678-1234-1234-1234-123456789abc"
            val projectId = "87654321-4321-4321-4321-210987654321"
            val mockSessionDto = SessionDto(
                sessionKey = SessionKey(sessionKey),
                projectId = ProjectId(projectId),
                currentContext = SessionContext(),
                lastActivity = Clock.System.now(),
                createdAt = Clock.System.now(),
                updatedAt = Clock.System.now()
            )
            coEvery { mockSessionService.createSession(any()) } returns mockSessionDto

            val createTool = toolProvider.getAsyncTools().first { it.name == "create_session" }
            val params = buildJsonObject {
                put("projectId", projectId)
            }

            val result = createTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON data (wrapping happens in McpToolHandler, not provider)
            result.shouldBeInstanceOf<JsonObject>()
            result["message"].shouldNotBe(null)
            result["sessionKey"]!!.jsonPrimitive.content shouldBe sessionKey
            result["projectId"]!!.jsonPrimitive.content shouldBe projectId
        }
    }

    "list_active_sessions should return raw session list data JSON" {
        runTest {
            val sessionKey = "12345678-1234-1234-1234-123456789abc"
            val mockSessionsList = SessionListDto(
                sessions = listOf(
                    SessionDto(
                        sessionKey = SessionKey(sessionKey),
                        projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                        currentContext = SessionContext(),
                        lastActivity = Clock.System.now(),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now()
                    )
                ),
                totalCount = 1
            )
            coEvery { mockSessionService.listActiveSessions() } returns mockSessionsList

            val listTool = toolProvider.getAsyncTools().first { it.name == "list_active_sessions" }
            val params = buildJsonObject {}

            val result = listTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON data from serialized DTO (wrapping happens in McpToolHandler, not provider)
            result.shouldBeInstanceOf<JsonObject>()
            result["sessions"].shouldNotBe(null)
            result["totalCount"]!!.jsonPrimitive.int shouldBe 1
            val sessions = result["sessions"]!!.jsonArray
            sessions shouldHaveSize 1
            // SessionKey is a value class and serializes as a primitive string
            sessions[0].jsonObject["sessionKey"]!!.jsonPrimitive.content shouldBe sessionKey
        }
    }

    "get_session should return raw session data JSON" {
        runTest {
            val sessionKey = "12345678-1234-1234-1234-123456789abc"
            val mockSessionDto = SessionDto(
                sessionKey = SessionKey(sessionKey),
                projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                currentContext = SessionContext(),
                lastActivity = Clock.System.now(),
                createdAt = Clock.System.now(),
                updatedAt = Clock.System.now()
            )
            val validSessionKey = SessionKey(sessionKey)
            coEvery { mockSessionService.getSession(validSessionKey) } returns mockSessionDto

            val getTool = toolProvider.getAsyncTools().first { it.name == "get_session" }
            val params = buildJsonObject {
                put("sessionKey", sessionKey)
            }

            val result = getTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON data from serialized DTO (wrapping happens in McpToolHandler, not provider)
            result.shouldBeInstanceOf<JsonObject>()
            // SessionKey is a value class and serializes as a primitive string
            result["sessionKey"].shouldNotBe(null)
            result["sessionKey"]!!.jsonPrimitive.content shouldBe sessionKey
        }
    }

    "get_next_task should pass its parameters on and return the task with the counts" {
        runTest {
            val projectId = UUID.randomUUID().toString()
            coEvery { mockIssueService.nextTask(ProjectId(projectId), "worker-1", true) } returns
                NextTaskDto(task = null, remaining = 3, inProgress = 2, blocked = 1)

            val result = toolProvider.invoke("get_next_task", buildJsonObject {
                put("projectId", projectId)
                put("assigneeId", "worker-1")
                put("claim", true)
            }).getOrThrow().jsonObject

            result["task"] shouldBe JsonNull
            result["remaining"]!!.jsonPrimitive.int shouldBe 3
            result["inProgress"]!!.jsonPrimitive.int shouldBe 2
            result["blocked"]!!.jsonPrimitive.int shouldBe 1
        }
    }
    
    "get_active_session should return raw session data JSON" {
        runTest {
            val sessionKey = "12345678-1234-1234-1234-123456789abc"
            val mockSessionsList = SessionListDto(
                sessions = listOf(
                    SessionDto(
                        sessionKey = SessionKey(sessionKey),
                        projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                        currentContext = SessionContext(),
                        lastActivity = Clock.System.now(),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now()
                    )
                ),
                totalCount = 1
            )
            coEvery { mockSessionService.listActiveSessions() } returns mockSessionsList

            val getActiveTool = toolProvider.getAsyncTools().first { it.name == "get_active_session" }
            val params = buildJsonObject {}

            val result = getActiveTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON data from serialized DTO (wrapping happens in McpToolHandler, not provider)
            result.shouldBeInstanceOf<JsonObject>()
            // SessionKey is a value class and serializes as a primitive string
            result["sessionKey"].shouldNotBe(null)
            result["sessionKey"]!!.jsonPrimitive.content shouldBe sessionKey
        }
    }

    "list_sessions should return raw session list data JSON" {
        runTest {
            val sessionKey = "12345678-1234-1234-1234-123456789abc"
            val mockSessionsList = SessionListDto(
                sessions = listOf(
                    SessionDto(
                        sessionKey = SessionKey(sessionKey),
                        projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                        currentContext = SessionContext(),
                        lastActivity = Clock.System.now(),
                        createdAt = Clock.System.now(),
                        updatedAt = Clock.System.now()
                    )
                ),
                totalCount = 1
            )
            coEvery { mockSessionService.listActiveSessions() } returns mockSessionsList

            val listAllTool = toolProvider.getAsyncTools().first { it.name == "list_sessions" }
            val params = buildJsonObject {}

            val result = listAllTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON data from serialized DTO (wrapping happens in McpToolHandler, not provider)
            result.shouldBeInstanceOf<JsonObject>()
            result["sessions"].shouldNotBe(null)
            result["totalCount"]!!.jsonPrimitive.int shouldBe 1
            val sessions = result["sessions"]!!.jsonArray
            sessions shouldHaveSize 1
            // SessionKey is a value class and serializes as a primitive string
            sessions[0].jsonObject["sessionKey"]!!.jsonPrimitive.content shouldBe sessionKey
        }
    }

    // TDD Cycle 3: Service Integration Tests
    "should call SessionApplicationService.createSession with correct parameters" {
        runTest {
            val mockSessionDto = SessionDto(
                sessionKey = SessionKey("12345678-1234-1234-1234-123456789abc"),
                projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                currentContext = SessionContext(),
                lastActivity = Clock.System.now(),
                createdAt = Clock.System.now(),
                updatedAt = Clock.System.now()
            )
            coEvery { mockSessionService.createSession(any()) } returns mockSessionDto

            val createTool = toolProvider.getAsyncTools().first { it.name == "create_session" }
            val projectId = UUID.randomUUID().toString()
            val params = buildJsonObject {
                put("projectId", projectId)
            }

            createTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            coVerify(exactly = 1) { 
                mockSessionService.createSession(match<CreateSessionCommand> { command ->
                    command.projectId?.value == projectId
                })
            }
        }
    }

    "should call SessionApplicationService.getSession with correct SessionKey" {
        runTest {
            val mockSessionDto = SessionDto(
                sessionKey = SessionKey("12345678-1234-1234-1234-123456789abc"),
                projectId = ProjectId("87654321-4321-4321-4321-210987654321"),
                currentContext = SessionContext(),
                lastActivity = Clock.System.now(),
                createdAt = Clock.System.now(),
                updatedAt = Clock.System.now()
            )
            val validSessionKey = SessionKey("12345678-1234-1234-1234-123456789abc")
            coEvery { mockSessionService.getSession(validSessionKey) } returns mockSessionDto

            val getTool = toolProvider.getAsyncTools().first { it.name == "get_session" }
            val params = buildJsonObject {
                put("sessionKey", "12345678-1234-1234-1234-123456789abc")
            }

            getTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            coVerify(exactly = 1) { 
                mockSessionService.getSession(validSessionKey)
            }
        }
    }

    "should call SessionApplicationService.listActiveSessions" {
        runTest {
            val mockSessionsList = SessionListDto(sessions = emptyList(), totalCount = 0)
            coEvery { mockSessionService.listActiveSessions() } returns mockSessionsList

            val listTool = toolProvider.getAsyncTools().first { it.name == "list_active_sessions" }
            val params = buildJsonObject {}

            listTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            coVerify(exactly = 1) { mockSessionService.listActiveSessions() }
        }
    }

    // TDD Cycle 4: Parameter Validation Tests
    "should throw IllegalArgumentException when projectId is missing for create_session" {
        runTest {
            val createTool = toolProvider.getAsyncTools().first { it.name == "create_session" }
            val params = buildJsonObject {
                // Missing projectId
            }

            val result = createTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params)
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            result.isFailure shouldBe true
            result.exceptionOrNull()?.message shouldContain "projectId is required"
        }
    }

    "should throw IllegalArgumentException when sessionKey is missing for get_session" {
        runTest {
            val getTool = toolProvider.getAsyncTools().first { it.name == "get_session" }
            val params = buildJsonObject {
                // Missing sessionKey
            }

            val result = getTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params)
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            result.isFailure shouldBe true
            result.exceptionOrNull()?.message shouldContain "sessionKey is required"
        }
    }

    "should throw IllegalArgumentException when session not found" {
        runTest {
            val validSessionKey = SessionKey("ffffffff-ffff-ffff-ffff-ffffffffffff")
            coEvery { mockSessionService.getSession(validSessionKey) } returns null

            val getTool = toolProvider.getAsyncTools().first { it.name == "get_session" }
            val params = buildJsonObject {
                put("sessionKey", "ffffffff-ffff-ffff-ffff-ffffffffffff")
            }

            val result = getTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params)
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            result.isFailure shouldBe true
            result.exceptionOrNull()?.message shouldContain "Session not found"
        }
    }

    // TDD Cycle 5: Enhanced Features Tests
    "get_next_task should not claim unless asked" {
        runTest {
            val projectId = UUID.randomUUID().toString()
            coEvery { mockIssueService.nextTask(ProjectId(projectId), null, false) } returns
                NextTaskDto(task = null, remaining = 0, inProgress = 0, blocked = 0)

            toolProvider.invoke("get_next_task", buildJsonObject { put("projectId", projectId) }).getOrThrow()

            coVerify(exactly = 1) { mockIssueService.nextTask(ProjectId(projectId), null, false) }
        }
    }

    "get_next_task should fail without projectId" {
        runTest {
            val result = toolProvider.invoke("get_next_task", buildJsonObject {})

            result.exceptionOrNull()?.message shouldContain "projectId is required"
            coVerify(exactly = 0) { mockIssueService.nextTask(any(), any(), any()) }
        }
    }

    "get_active_session should handle empty session list" {
        runTest {
            val mockSessionsList = SessionListDto(sessions = emptyList(), totalCount = 0)
            coEvery { mockSessionService.listActiveSessions() } returns mockSessionsList

            val getActiveTool = toolProvider.getAsyncTools().first { it.name == "get_active_session" }
            val params = buildJsonObject {}

            val result = getActiveTool.handler.let { handler ->
                when (handler) {
                    is ToolHandler.Async -> handler.handler(params).getOrThrow()
                    else -> throw IllegalStateException("Expected async handler")
                }
            }

            // Should return raw JSON with no-active-session message
            result.shouldBeInstanceOf<JsonObject>()
            result["id"]!!.jsonPrimitive.content shouldBe "no-active-session"
            result["message"]!!.jsonPrimitive.content shouldBe "No active session found"
        }
    }
})

private suspend fun DefaultSessionToolProvider.invoke(name: String, params: JsonObject): Result<JsonElement> =
    (getAsyncTools().first { it.name == name }.handler as ToolHandler.Async).handler(params)
