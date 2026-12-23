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
    private val memory = RequestMemory("context fixture", listOf("project:fixture"), listOf("PROJECT" to "fixture"))

    @Test fun evictedToolImageDoesNotSendEmptyData() = runTest {
        val missing = com.aharou.feature.agent.domain.model.AgentImage.lazy("image/png") { "" }
        val tool = AgentMessage.ToolResultMessage(toolName = "browser", result = "ok", images = listOf(missing))
        val projected = projector.project(listOf(tool), null).messages.single() as AgentMessage.ToolResultMessage
        assertTrue(projected.images.isEmpty())
        assertEquals("ok", projected.result)
        assertEquals(1, tool.images.size)
    }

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
        val history = listOf(user, old) + List(15) { old.copy(id = "recent-$it") }
        val request = projector.project(history, memory)
        assertTrue((request.messages.first() as AgentMessage.UserMessage).content.contains(memory.content))
        val folded = request.messages[1] as AgentMessage.ToolResultMessage
        assertTrue(folded.result.contains("/stored.log"))
        assertTrue(folded.result.length < old.result.length)
        assertSame(history.last(), request.messages.last())
        assertEquals("request", user.content)
        assertEquals(memory.names, request.injectedNames)
        assertEquals(memory.inlineKeys, request.inlineKeys)
        assertEquals(ContextTokenEstimator.estimate(system, request.messages, emptyList()), request.breakdown.total)
    }

    @Test fun noUserMessageDoesNotClaimMemory() = runTest {
        val history = listOf(AgentMessage.AssistantMessage(content = "summary"))
        val request = projector.project(history, memory)
        assertSame(history, request.messages)
        assertTrue(request.injectedNames.isEmpty())
        assertTrue(request.inlineKeys.isEmpty())
    }

    private val scope = TurnScope("session", "provider", "model")
    private val cache = TurnCache<UsageCheckpoint>()
    private val user = AgentMessage.UserMessage(content = "first")
    private val next = AgentMessage.UserMessage(content = "next")
    private val reply = AgentMessage.AssistantMessage(content = "answer", inputTokens = 130)
    private val context = AgentContext(null, null, "/test", null, history = listOf(user, reply),
        lastInputTokens = reply.inputTokens, sessionId = scope.session)

    private suspend fun rememberRequest(sent: List<AgentMessage>) {
        val budget = LlmCallBudgetState(cache)
        budget.initialize(context.copy(history = emptyList(), lastInputTokens = 0), projector, memory, scope, sent, false)
        budget.record(projector, projector.project(sent, memory), reply.inputTokens, reply.id, true)
    }

    @Test fun baselineUsesPreviousRequestOnlyAndStaysResetAfterCompression() = runTest {
        rememberRequest(listOf(user))
        val budget = LlmCallBudgetState(cache)
        budget.initialize(context, projector, memory, scope, context.history + next, false)
        assertEquals(130, budget.baselineUsage)
        assertEquals(projector.project(listOf(user), memory).breakdown.total, budget.baselineEstimate)
        budget.resetBaseline()
        budget.initialize(context, projector, memory, scope, context.history + next, false)
        assertEquals(0, budget.baselineUsage)
        assertEquals(0, budget.baselineEstimate)
    }

    @Test fun recoveredRawResultIsCountedBeforeTheFirstCall() = runTest {
        val tool = AgentMessage.ToolResultMessage(toolName = "search", result = "汉".repeat(60_000))
        rememberRequest(listOf(user, tool.copy(modelResult = "archived")))
        val ctx = context.copy(history = listOf(user, tool, reply))
        val budget = LlmCallBudgetState(cache)
        budget.initialize(ctx, projector, memory, scope, ctx.history + next, false)
        val estimate = projector.project(ctx.history + next, memory).breakdown.total
        assertEquals(0, budget.baselineUsage)
        assertTrue(ContextTokenEstimator.forCompactionTrigger(estimate, budget.baselineEstimate, budget.baselineUsage) > 60_000)
        assertEquals(estimate, ContextTokenEstimator.calibrated(estimate, budget.baselineEstimate, budget.baselineUsage))
    }

    @Test fun coldStartAndMismatchedContextNeverUseStaleUsage() = runTest {
        suspend fun checkCold(ctx: AgentContext = context, key: TurnScope = scope, mem: RequestMemory = memory,
                              masked: Boolean = false, source: RequestProjector = projector) {
            val budget = LlmCallBudgetState(cache)
            budget.initialize(ctx, source, mem, key, ctx.history + next, masked)
            assertEquals(0, budget.baselineUsage)
        }
        checkCold()
        rememberRequest(listOf(user))
        checkCold(context.copy(history = listOf(user.copy(content = "other"), reply)))
        checkCold(context.copy(history = listOf(user, reply.copy(id = "rewound"))))
        checkCold(context.copy(lastInputTokens = 99))
        checkCold(key = scope.copy(model = "other"))
        checkCold(key = scope.copy(provider = "other"))
        checkCold(key = scope.copy(session = "other"))
        checkCold(mem = RequestMemory("changed fixture", emptyList()))
        checkCold(masked = true)
        checkCold(source = RequestProjector("changed system", emptyList(), true, false, mockk(), 0))
    }

    @Test fun intraTurnCalibrationSurvivesToolCallsButNotModelSwitch() = runTest {
        val budget = LlmCallBudgetState(cache)
        val messages = context.history + next
        budget.initialize(context, projector, memory, scope, messages, false)
        budget.record(projector, projector.project(messages, memory), 115, "tool", false)
        budget.initialize(context, projector, memory, scope, messages, false)
        assertEquals(115, budget.baselineUsage)
        budget.initialize(context, projector, memory, scope.copy(model = "other"), messages, false)
        assertEquals(0, budget.baselineUsage)
        assertEquals(null, cache[scope])
    }
}
