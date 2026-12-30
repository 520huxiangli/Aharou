package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestion
import com.aharou.feature.agent.domain.workflow.InterruptedTailShape
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRecoveryControllerTest {
    @Test fun switchingClearsThePreviousPromptWhileTheNextHistoryLoads() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val runs = SessionRunRegistry()
        try {
            val history = mockk<MessagePersistenceUseCase>()
            val next = CompletableDeferred<List<AgentMessage>>()
            coEvery { history.buildHistory("a", any()) } returns listOf(AgentMessage.UserMessage(content = "first"))
            coEvery { history.buildHistory("b", any()) } coAnswers { next.await() }
            val controller = ChatRecoveryController(history, mockk(), runs)
            val current = MutableStateFlow<ChatSession?>(ChatSession("a", "A", 0L, 0L, "/one"))
            runs.currentWorkspace.value = "/one"
            runs.currentSessionId.value = "a"
            val prompts = controller.resumableTail(current, MutableStateFlow(null), backgroundScope)
            backgroundScope.launch { prompts.collect() }
            runCurrent()
            val first = requireNotNull(prompts.value)
            assertEquals("first", first.lastUserText)
            runs.currentSessionId.value = "b"
            runCurrent()
            assertNull(prompts.value)
            current.value = ChatSession("b", "B", 0L, 0L, "/one")
            runCurrent()
            assertNull(prompts.value)
            next.complete(listOf(AgentMessage.UserMessage(content = "second")))
            runCurrent()
            assertEquals("b", prompts.value?.sessionId)
            assertEquals("second", prompts.value?.lastUserText)
            assertFalse(controller.claimContinuation(first, prompts.value, current.value, null))
        } finally {
            runs.executionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun onlyTheLatestIdleSessionCanClaimTheOriginalQuestionOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val runs = SessionRunRegistry()
        try {
            val controller = ChatRecoveryController(mockk(), mockk(), runs)
            val session = ChatSession("a", "test", 0L, 0L, "/one")
            fun tail() = ResumableTail("a", "/one", InterruptedTailShape.UNANSWERED_USER_TURN, "original")
            val current = tail()
            fun claim() = controller.claimContinuation(current, current, session, null)
            runs.currentWorkspace.value = "/one"
            runs.currentSessionId.value = "b"
            assertFalse(claim())
            runs.currentSessionId.value = "a"
            runs.currentWorkspace.value = "/two"
            assertFalse(claim())
            runs.currentWorkspace.value = "/one"
            assertFalse(controller.claimContinuation(current, tail(), session, null))
            assertFalse(controller.claimContinuation(current, current, session.copy(id = "b"), null))
            assertFalse(controller.claimContinuation(current, current, session, PendingUserQuestion("q", emptyList(), "a")))
            for (busy in listOf(AgentUIState.Loading, AgentUIState.Streaming)) {
                runs.agentStates.value = mapOf("a" to busy)
                assertFalse(claim())
            }
            runs.agentStates.value = emptyMap()
            runs.stopping["a"] = CompletableDeferred()
            assertFalse(claim())
            runs.stopping.remove("a")?.complete(Unit)
            runs.activeSessions.value = setOf("a")
            assertFalse(claim())
            runs.activeSessions.value = emptySet()
            runs.runningCommandSessions.value = setOf("a")
            assertFalse(claim())
            runs.runningCommandSessions.value = emptySet()
            assertTrue(claim())
            assertEquals("original", controller.continueModelRequest(current))
            assertFalse(claim())
        } finally {
            runs.executionScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
