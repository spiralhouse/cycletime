package io.spiralhouse.cycletime.unit.mcp.sdk.adapters.tools

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.shouldBe
import io.spiralhouse.cycletime.mcp.sdk.MCPSdkServer
import io.spiralhouse.cycletime.unit.mocks.MockSDKToolExecutor
import io.spiralhouse.cycletime.unit.mocks.MCPSdkServerTestFactory
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Tests for the execute_workflow_stage tool adapter.
 */
class ExecuteWorkflowStageAdapterTest : StringSpec({

    "should register execute_workflow_stage tool with SDK" {
        // Given
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        val tools = executor.listTools()

        // Then
        tools shouldContain "workflow_execute_workflow_stage"
    }

    "should return an error result for an unknown workflow" {
        // Given
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        val arguments = buildJsonObject {
            put("workflowId", JsonPrimitive("00000000-0000-0000-0000-000000000000"))
            put("stage", JsonPrimitive("IN_PROGRESS"))
            put("issueId", JsonPrimitive("00000000-0000-0000-0000-000000000000"))
        }

        val result = executor.executeTool(
            toolName = "workflow_execute_workflow_stage",
            arguments = arguments
        )

        // Then
        result.isError shouldBe true
    }

    "should return error when required fields missing" {
        // Given
        val mcpServer = MCPSdkServerTestFactory.createWithProviders()
        val executor = MockSDKToolExecutor(mcpServer.server)

        val arguments = buildJsonObject {
            put("workflowId", JsonPrimitive("workflow-123"))
            // Missing stage (required)
        }

        // When
        val result = executor.executeTool(
                toolName = "workflow_execute_workflow_stage",
                arguments = arguments
            )

        // Then - SDK returns error result instead of throwing
        result shouldNotBe null
        result.isError shouldBe true
    }
})
