package com.aharou.feature.agent.domain.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.presentation.MessageRole
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class SubAgentDeliveryTest {
    @Before fun setup() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any<String>()) } returns Unit
    }

    @After fun cleanup() = unmockkObject(FileLogger)

    private fun row(role: MessageRole, text: String) = AgentMessageEntity(
        id = "row", sessionId = "s", role = role.name, content = text, timestamp = 1L
    )

    @Test fun failureAndStopOverrideEvenVerifiedText() = runTest {
        val message = row(MessageRole.ASSISTANT, "检查完成\n```json\n{\"status\":\"complete\",\"summary\":\"ok\"}\n```")
        val result = SubAgentResultInspector.inspect("s", listOf(message))
        assertTrue(result.verdict.accepted)
        assertSame(result, result.withRuntime(SubAgentConclusionJudge.runtimeBlocker(SubAgentEventType.COMPLETED)))
        for (type in listOf(SubAgentEventType.FAILED, SubAgentEventType.STOPPED, SubAgentEventType.RUN_STARTED)) {
            val blocked = result.withRuntime(SubAgentConclusionJudge.runtimeBlocker(type))
            assertFalse(blocked.verdict.accepted)
            if (type == SubAgentEventType.RUN_STARTED) {
                assertNull(blocked.report)
                assertTrue(blocked.conclusion.isEmpty())
            } else {
                assertEquals(if (type == SubAgentEventType.FAILED) "failed" else "partial", requireNotNull(blocked.report).effectiveStatus)
            }
            assertFalse("DELIVERED" in blocked.renderDetail())
            assertTrue("交付判定：未交付" in blocked.renderDetail())
        }
    }

    @Test fun oldAnswerAndIntermediateToolCallsAreNotFinalAnswers() = runTest {
        val history = listOf(row(MessageRole.ASSISTANT, "旧回答").copy(inputTokens = 7), row(MessageRole.USER, "续做"))
        val progress = row(MessageRole.ASSISTANT, "正在检查").copy(toolCallsJson = "[{}]")
        for (rows in listOf(history, history + progress, history + progress + row(MessageRole.TOOL, "ok"))) {
            val result = SubAgentResultInspector.inspect("s", rows)
            assertEquals(SubAgentTermination.EMPTY_CONCLUSION, result.verdict.termination)
            assertEquals(7, result.inputTokens)
        }
        assertTrue(SubAgentResultInspector.inspect("s", history + row(MessageRole.ASSISTANT, "新回答")).verdict.accepted)
    }

    @Test fun bareCompletionIsNotEvidenceAndOrdinaryJsonIsNotAClaim() = runTest {
        val bare = row(MessageRole.ASSISTANT, "已完成。")
        assertFalse(SubAgentResultInspector.inspect("s", listOf(bare)).verdict.accepted)
        val text = "```json\n{\"count\":3}\n```"
        val result = SubAgentResultInspector.inspect("s", listOf(row(MessageRole.ASSISTANT, text)))
        assertEquals(text, result.conclusion)
        assertTrue(result.verdict.accepted)
    }

    @Test fun explicitPartialOrFailedClaimIsNeverDelivery() = runTest {
        for (status in listOf("partial", "failed")) {
            val answer = row(MessageRole.ASSISTANT, "已核对部分文件\n```json\n{\"status\":\"$status\"}\n```")
            assertFalse(SubAgentResultInspector.inspect("s", listOf(answer)).verdict.accepted)
        }
    }
}
