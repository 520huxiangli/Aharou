package com.aharou.feature.agent.domain.tool

import com.aharou.feature.agent.domain.memory.MemoryRepository
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ToolCallGuardTest {
    private val receipts = mockk<ToolCallReceiptRepository>(relaxed = true)
    private val guard = ToolCallGuard(mockk<MemoryRepository>(relaxed = true), receipts, mockk(relaxed = true))
    private val context = AgentContext(currentFile = null, selectedCode = null, projectRoot = "", language = null, sessionId = "session")

    private fun failing(error: Throwable) = object : AgentTool() {
        override val name = "fixture"
        override val description = "fixture"
        override val parameters = emptyMap<String, ToolParameter>()
        override suspend fun execute(args: Map<String, JsonElement>): ToolResult = throw error
    }

    @Test fun thrownErrorIsPreservedAndRecordedUnknown() = runTest {
        coEvery { receipts.beginExecution(any(), any(), any()) } returns 9L
        val error = IllegalStateException("fixture")
        try { guard.wrap(failing(error)).executeWithContext(emptyMap(), context) }
        catch (actual: Throwable) { assertSame(error, actual) }
        coVerify { receipts.finishExecution(9L, "fixture", any(), null, any(), any(), false) }
    }

    @Test fun cancellationIsPreservedAndRecordedInterrupted() = runTest {
        coEvery { receipts.beginExecution(any(), any(), any()) } returns 9L
        val error = CancellationException("fixture")
        try { guard.wrap(failing(error)).executeWithContext(emptyMap(), context) }
        catch (actual: Throwable) { assertSame(error, actual) }
        coVerify { receipts.finishExecution(9L, "fixture", any(), null, any(), any(), true) }
    }

    @Test fun sessionHistoryCanBeReleased() {
        repeat(2) { guard.record("fixture", mapOf("tool_title" to JsonPrimitive("t$it")), context, true, "failed") }
        assertNotNull(guard.beforeInvoke("fixture", emptyMap(), context))
        guard.clearSession("session")
        assertNull(guard.beforeInvoke("fixture", emptyMap(), context))
    }

    @Test fun anonymousHistoryLivesOnlyWithinItsOwnTurn() = runTest {
        val registry = ToolRegistry(guard)
        val anonymous = context.copy(sessionId = null, inputMessageId = "a")
        registry.withTurn(anonymous) {
            registry.withTurn(anonymous) {
                repeat(2) { guard.record("fixture", emptyMap(), anonymous, true, "failed") }
            }
            assertNotNull(guard.beforeInvoke("fixture", emptyMap(), anonymous))
            assertNull(guard.beforeInvoke("fixture", emptyMap(), anonymous.copy(inputMessageId = "b")))
            assertNull(guard.beforeInvoke("fixture", emptyMap(), anonymous.copy(projectRoot = "/other")))
            assertNull(guard.beforeInvoke("fixture", emptyMap(), anonymous.copy(sessionId = "no-session:")))
        }
        assertNull(guard.beforeInvoke("fixture", emptyMap(), anonymous))
    }

    @Test fun bothWrappersPreservePreflightAvailabilityAndPreview() = runTest {
        val preview = PendingToolPermission("call", "fixture", "title", "summary", "details", "args")
        open class Fixture : AgentTool() {
            override val name = "fixture"
            override val description = "fixture"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun isAvailable() = false
            override fun argumentError(args: Map<String, JsonElement>) = "invalid"
            override suspend fun buildPermissionPreview(callId: String, args: Map<String, JsonElement>, context: AgentContext) = preview
        }
        val streaming = object : Fixture(), StreamingAgentTool {
            override fun executeStream(args: Map<String, JsonElement>, context: AgentContext): Flow<ToolStreamEvent> = flow {}
        }
        for (tool in listOf(Fixture(), streaming)) {
            val wrapped = guard.wrap(tool)
            assertEquals(false, wrapped.isAvailable())
            assertEquals("invalid", wrapped.argumentError(emptyMap()))
            assertSame(preview, wrapped.buildPermissionPreview("call", emptyMap(), context))
        }
    }

    @Test fun streamWithoutCompletedRecordsUnknownOnce() = runTest {
        coEvery { receipts.beginExecution(any(), any(), any()) } returns 9L
        val tool = object : AgentTool(), StreamingAgentTool {
            override val name = "fixture"
            override val description = "fixture"
            override val parameters = emptyMap<String, ToolParameter>()
            override suspend fun execute(args: Map<String, JsonElement>) = ToolResult.Success(JsonPrimitive("ok"))
            override fun executeStream(args: Map<String, JsonElement>, context: AgentContext): Flow<ToolStreamEvent> = flow {}
        }
        val values = (guard.wrap(tool) as StreamingAgentTool).executeStream(emptyMap(), context).toList()
        assertEquals(0, values.size)
        coVerify(exactly = 1) { receipts.finishExecution(9L, "fixture", any(), null, any(), any(), false) }
    }
}
