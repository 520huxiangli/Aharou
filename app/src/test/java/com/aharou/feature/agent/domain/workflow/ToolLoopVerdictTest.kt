package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.isExplicitContinuation
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具循环判重与三级熔断（[toolLoopVerdict]）。
 *
 * 判定键是「工具名 + 参数 + 结果哈希」：只看调用本身会把「反复查同一个命令但结果在变」误判成死循环，
 * 所以这里的核心用例是「结果变了要重新计数」。
 */
class ToolLoopVerdictTest {

    private fun repeatCalls(
        count: Int,
        toolName: String = "Bash",
        command: String = "ls",
        result: String = "ok",
        idPrefix: String = "call"
    ): List<AgentMessage> {
        val messages = mutableListOf<AgentMessage>()
        repeat(count) { index ->
            val callId = "$idPrefix-$index"
            messages += AgentMessage.AssistantMessage(
                content = "",
                toolCalls = listOf(
                    ToolCall(
                        id = callId,
                        name = toolName,
                        arguments = mapOf("command" to JsonPrimitive(command))
                    )
                )
            )
            messages += AgentMessage.ToolResultMessage(
                id = callId,
                toolName = toolName,
                result = result
            )
        }
        return messages
    }

    private fun pair(id: String, name: String, result: String, action: String = "get"): List<AgentMessage> {
        val args = mapOf("action" to JsonPrimitive(action), "tool_title" to JsonPrimitive(id))
        return listOf(
            AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall(id, name, args))),
            AgentMessage.ToolResultMessage(id, name, result)
        )
    }

    private val first = AgentMessage.UserMessage("first", "complete the task")
    private val next = AgentMessage.UserMessage("next", "继续")
    private val todo = pair("plan", "todo", """{"status":"success","data":{"total":3,"completed":1}}""")
    private val before = listOf(first) + todo + pair("old", "config", "same")
    private val after = pair("new", "config", "same")

    @Test fun explicitContinuationWarnsWithoutIncrementingTheCircuitBreaker() {
        assertTrue(isExplicitContinuation(" 继续！"))
        assertFalse(isExplicitContinuation("继续看另一份文件"))
        val messages = before + next + after
        assertTrue(repeatedReadOnContinuation(messages, next.id, 1))
        assertEquals(1, toolLoopVerdict(messages).repeatCount)
        assertFalse(repeatedReadOnContinuation(messages, null, 1))
        assertFalse(repeatedReadOnContinuation(messages, "missing", 1))
    }

    @Test fun aSecondContinuationCanStillSeeTheUnfinishedTaskButANewTopicCannot() {
        val continuation = AgentMessage.UserMessage("more", "接着做")
        val read = pair("again", "config", "same")
        val older = before + next + after
        assertTrue(repeatedReadOnContinuation(older + continuation + read, "more", 1))
        assertFalse(repeatedReadOnContinuation(older + next.copy(id = "topic", content = "new task") +
            after + continuation + read, "more", 1))
    }

    @Test fun changedResultsWritesAndBackgroundWaitsAreNotStalls() {
        assertFalse(repeatedReadOnContinuation(before + next + pair("new", "config", "changed"), next.id, 1))
        assertFalse(repeatedReadOnContinuation(before + next + pair("new", "config", "same", "set"), next.id, 1))
        assertFalse(repeatedReadOnContinuation(before + pair("write", "editFile", "ok") + next + after, next.id, 1))
        val wait = pair("wait", "terminal", "running", "read")
        assertFalse(repeatedReadOnContinuation(before + wait + next + wait, next.id, 1))
    }

    @Test fun missingMalformedAndClearedChecklistsAreNotPending() {
        val read = pair("old", "config", "same")
        assertFalse(repeatedReadOnContinuation(listOf(first) + read + next + after, next.id, 1))
        for (result in listOf("bad", "{}", """{"status":"success","data":{"total":0,"completed":0}}""")) {
            val events = before + pair("reset", "todo", result) + read + next + after
            assertFalse(repeatedReadOnContinuation(events, next.id, 1))
        }
    }

    @Test
    fun empty_history_has_no_verdict() {
        assertEquals(ToolLoopLevel.NONE, toolLoopVerdict(emptyList()).level)
    }

    @Test
    fun single_call_is_not_a_loop() {
        assertEquals(ToolLoopLevel.NONE, toolLoopVerdict(repeatCalls(1)).level)
    }

    @Test
    fun below_warning_threshold_stays_silent() {
        val verdict = toolLoopVerdict(repeatCalls(ToolLoopThresholds.WARNING - 1))
        assertEquals(ToolLoopLevel.NONE, verdict.level)
        assertEquals(ToolLoopThresholds.WARNING - 1, verdict.repeatCount)
    }

    @Test
    fun reaches_each_threshold_in_order() {
        assertEquals(ToolLoopLevel.WARNING, toolLoopVerdict(repeatCalls(ToolLoopThresholds.WARNING)).level)
        assertEquals(ToolLoopLevel.CRITICAL, toolLoopVerdict(repeatCalls(ToolLoopThresholds.CRITICAL)).level)
        assertEquals(
            ToolLoopLevel.CIRCUIT_BREAK,
            toolLoopVerdict(repeatCalls(ToolLoopThresholds.CIRCUIT_BREAK)).level
        )
    }

    @Test
    fun changed_result_breaks_the_loop_chain() {
        // 前 29 次同结果，最后一次结果变了：说明拿到了新信息，不该判成循环
        val messages = repeatCalls(ToolLoopThresholds.CIRCUIT_BREAK - 1).toMutableList()
        val callId = "call-last"
        messages += AgentMessage.AssistantMessage(
            content = "",
            toolCalls = listOf(
                ToolCall(callId, "Bash", mapOf("command" to JsonPrimitive("ls")))
            )
        )
        messages += AgentMessage.ToolResultMessage(
            id = callId,
            toolName = "Bash",
            result = "different output"
        )
        val verdict = toolLoopVerdict(messages)
        assertEquals(1, verdict.repeatCount)
        assertEquals(ToolLoopLevel.NONE, verdict.level)
    }

    @Test
    fun different_arguments_are_counted_separately() {
        val messages = repeatCalls(ToolLoopThresholds.WARNING, command = "ls", idPrefix = "a") +
            repeatCalls(ToolLoopThresholds.CRITICAL, command = "pwd", idPrefix = "b")
        // 最新一条是 pwd，只数 pwd 的连续重复
        assertEquals(ToolLoopThresholds.CRITICAL, toolLoopVerdict(messages).repeatCount)
    }

    @Test
    fun wait_poll_tools_never_circuit_break() {
        // 轮询类工具（等任务/等终端）反复查询是正常行为，只提醒不熔断
        val verdict = toolLoopVerdict(repeatCalls(ToolLoopThresholds.CIRCUIT_BREAK + 5, toolName = "terminal"))
        assertEquals(ToolLoopLevel.CRITICAL, verdict.level)
        assertEquals("terminal", verdict.toolName)
    }

    @Test
    fun user_message_resets_the_window() {
        val messages = repeatCalls(ToolLoopThresholds.CRITICAL, idPrefix = "old") +
            AgentMessage.UserMessage(content = "继续") +
            repeatCalls(3, idPrefix = "new")
        // 新一轮任务只算最后一次用户消息之后的记录
        val verdict = toolLoopVerdict(messages)
        assertEquals(ToolLoopLevel.NONE, verdict.level)
        assertEquals(3, verdict.repeatCount)
    }
}
