package com.aharou.feature.agent.presentation.component

import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatEntryMotionTest {
    private val user = AgentUIMessage("user", MessageRole.USER, "question", timestamp = 10L)
    private val answer = AgentUIMessage("answer", MessageRole.ASSISTANT, "response", timestamp = 11L)
    private val scheduler = MessageEntryScheduler()

    private fun schedule(vararg messages: AgentUIMessage) =
        scheduler.schedule(messages.toList(), staggerMs = 10, maxDelayMs = 25)

    @Test
    fun existingConversationAndContentUpdatesNeverAnimate() {
        assertTrue(schedule(user, answer).isEmpty())
        assertTrue(schedule(user, answer.copy(content = "updated")).isEmpty())
        assertTrue(schedule(user).isEmpty())
        assertTrue(schedule(user, answer).isEmpty())
    }

    @Test
    fun firstUserAndAssistantInReadyEmptySessionEnterOnce() {
        assertTrue(schedule().isEmpty())
        assertEquals(mapOf(user.id to 0L), schedule(user))
        assertEquals(mapOf(answer.id to 0L), schedule(user, answer))
        assertTrue(schedule(user, answer).isEmpty())
    }

    @Test
    fun ignoresPrependedHistoryEvenAtSameTimestampAndAllowsSlidingWindowAppend() {
        schedule(user)
        val older = user.copy(id = "older")
        assertEquals(mapOf(answer.id to 0L), schedule(older, user, answer))
        val next = user.copy(id = "next", timestamp = answer.timestamp)
        assertEquals(mapOf(next.id to 0L), schedule(answer, next))
    }

    @Test
    fun replacementWindowAndNonBubbleRecordsDoNotAnimate() {
        schedule(user)
        assertTrue(schedule(answer).isEmpty())
        val notification = user.copy(id = "notice", timestamp = 12L, isBackgroundNotification = true)
        val summary = answer.copy(id = "summary", timestamp = 13L, isContextSummary = true)
        assertTrue(schedule(answer, notification, summary).isEmpty())
    }

    @Test
    fun toolBurstUsesBoundedStaggerWithoutDelayingAssistant() {
        schedule(user)
        val tools = (1..5).map { AgentUIMessage("t$it", MessageRole.TOOL, "done", timestamp = user.timestamp) }
        val result = schedule(user, *tools.toTypedArray(), answer)
        assertEquals(listOf(0L, 10L, 20L, 25L, 25L), tools.map { result[it.id] })
        assertEquals(0L, result[answer.id])
    }
}
