package io.spiralhouse.cycletime.unit.mcp.sdk.adapters.tools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.mcp.sdk.MCPSdkServer
import io.spiralhouse.cycletime.unit.mocks.MockSDKToolExecutor
import io.spiralhouse.cycletime.unit.mocks.MCPSdkServerTestFactory
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Tests for the get_next_task tool adapter.
 */
class GetNextTaskAdapterTest : StringSpec({

    "should register get_next_task tool with SDK" {
        // Given
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        // When - This WILL FAIL in RED phase
        val tools = executor.listTools()

        // Then
        tools shouldContain "session_get_next_task"
    }

    "should return an error result without projectId" {
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        val result = executor.executeTool(toolName = "session_get_next_task")

        result.isError shouldBe true
    }

    "should return an error result for an unknown project" {
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        val result = executor.executeTool(
            toolName = "session_get_next_task",
            arguments = buildJsonObject {
                put("projectId", JsonPrimitive("00000000-0000-0000-0000-000000000000"))
            }
        )

        result.isError shouldBe true
    }
})
