package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider.RequestMemory
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestProjectionTest {
    private val system = "system with middleware"
    private val projector = RequestProjector(system, emptyList(), true, false, mockk(), 0)
    private val memory = RequestMemory("context fixture", listOf("project:fixture"))

    @Test fun ocrReusesOnlyUnchangedMessagesWithinOneRequest() = runTest {
        val engine = mockk<com.aharou.feature.agent.domain.ocr.TesseractOcrEngine>()
        val image = com.aharou.feature.agent.domain.model.AgentImage("image/png", "image-data")
        val input = AgentMessage.UserMessage(content = "old", images = listOf(image))
        io.mockk.coEvery { engine.recognize(image) } returns "fixture"
        val textOnly = RequestProjector(system, emptyList(), false, true, engine, 0)
        textOnly.project(listOf(input), null)
        val same = textOnly.project(listOf(input), null)
        assertTrue((same.messages.single() as AgentMessage.UserMessage).content.contains("fixture"))
        io.mockk.coVerify(exactly = 1) { engine.recognize(image) }
        val changed = textOnly.project(listOf(input.copy(content = "new")), null)
        assertTrue((changed.messages.single() as AgentMessage.UserMessage).content.startsWith("new"))
        io.mockk.coVerify(exactly = 2) { engine.recognize(image) }
    }

    @Test fun estimateUsesFoldedHistoryAndMemoryWithoutChangingStoredMessages() = runTest {
        val user = AgentMessage.UserMessage(content = "request")
        val old = AgentMessage.ToolResultMessage(toolName = "sample",
            result = """{"output_path":"/stored.log","data":"${"x".repeat(12000)}"}""")
        val history = listOf(user, old) + List(8) { old.copy(id = "recent-$it") }
        val request = projector.project(history, memory)
        assertTrue((request.messages.first() as AgentMessage.UserMessage).content.contains(memory.content))
        val folded = request.messages[1] as AgentMessage.ToolResultMessage
        assertTrue(folded.result.contains("/stored.log"))
        assertTrue(folded.result.length < old.result.length)
        assertSame(history.last(), request.messages.last())
        assertEquals("request", user.content)
        assertEquals(memory.names, request.injectedNames)
        assertEquals(ContextTokenEstimator.estimate(system, request.messages, emptyList()), request.breakdown.total)
    }

    @Test fun noUserMessageDoesNotClaimMemory() = runTest {
        val history = listOf(AgentMessage.AssistantMessage(content = "summary"))
        val request = projector.project(history, memory)
        assertSame(history, request.messages)
        assertTrue(request.injectedNames.isEmpty())
    }

    @Test fun baselineUsesPreviousRequestOnlyAndStaysResetAfterCompression() = runTest {
        val previous = listOf(AgentMessage.UserMessage(content = "first"))
        val history = previous + AgentMessage.AssistantMessage(content = "answer", inputTokens = 130)
        val ctx = AgentContext(null, null, "/test", null, history = history, lastInputTokens = 130)
        val budget = LlmCallBudgetState()
        budget.initialize(ctx, projector, memory)
        assertEquals(130, budget.baselineUsage)
        assertEquals(projector.project(previous, memory).breakdown.total, budget.baselineEstimate)
        budget.baselineEstimate = 0
        budget.baselineUsage = 0
        budget.initialize(ctx, projector, memory)
        assertEquals(0, budget.baselineUsage)
        assertEquals(0, budget.baselineEstimate)
    }
}
