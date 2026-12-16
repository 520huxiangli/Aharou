package com.aharou.feature.agent.domain.reminder

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.workflow.StatefulAgentWorkflow.AgentAction
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TurnEndReminderTest {
    private val rule = ReminderRule(
        id = "probe", layer = ReminderLayer.TURN_END, tools = listOf("readFile"), message = "check",
        conditions = listOf(
            ReminderCondition.TriggerCondition(listOf(ReminderCondition.IsError(true))),
            ReminderCondition.ResolveCondition(listOf(ReminderCondition.IsError(false)))
        )
    )
    private val repository = mockk<ReminderRepository>()
    private val engine = ReminderEngine(repository)
    private val user = AgentMessage.UserMessage("current", "task")
    private val answer = AgentAction.LlmResponse(AIResponse("reply"), "answer")

    private fun trace(id: String, error: Boolean, tool: String = "readFile") = listOf(
        AgentMessage.AssistantMessage(content = "", toolCalls = listOf(ToolCall(id, tool, emptyMap()))),
        AgentMessage.ToolResultMessage(id, tool, if (error) "{\"status\":\"error\"}" else "{\"status\":\"success\"}")
    )

    @Test fun oldFailureAndMissingInputNeverResumeANewTask() = runTest {
        coEvery { repository.rules(any()) } returns listOf(rule)
        val history = trace("old", true) + user + AgentMessage.AssistantMessage(content = "busy")
        assertNull(engine.turnEndReminder(history, null, answer, user.id))
        assertNull(engine.turnEndReminder(trace("missing", true), null, answer, user.id))
    }

    @Test fun onlyUnresolvedFailuresAfterTheCurrentInputTrigger() = runTest {
        coEvery { repository.rules(any()) } returns listOf(rule)
        val failed = listOf(user) + trace("bad", true)
        assertNotNull(engine.turnEndReminder(failed, null, answer, user.id))
        assertNull(engine.turnEndReminder(failed + trace("ok", false), null, answer, user.id))
        assertNotNull(engine.turnEndReminder(failed + trace("ok", false) + trace("next", true), null, answer, user.id))
        assertNull(engine.turnEndReminder(listOf(user) + trace("other", true, "search"), null, answer, user.id))
    }

    @Test fun decoratedErrorsStillTriggerAndMisorderedResultsAreIgnored() = runTest {
        coEvery { repository.rules(any()) } returns listOf(rule)
        val pair = trace("bad", true)
        val result = pair.last() as AgentMessage.ToolResultMessage
        val decorated = result.copy(result = result.result + "\n\n【规则提醒】note")
        assertNotNull(engine.turnEndReminder(listOf(user, pair.first(), decorated), null, answer, user.id))
        assertNull(engine.turnEndReminder(listOf(user, result, pair.first()), null, answer, user.id))
        assertNull(engine.turnEndReminder(listOf(user, pair.first(), result.copy(toolName = "list")), null, answer, user.id))
    }

    @Test fun disabledRulesAndUnpairedCallsAreNotProgressEvidence() = runTest {
        val failed = listOf(user) + trace("bad", true)
        coEvery { repository.rules(any()) } returns listOf(rule.copy(enabled = false))
        assertNull(engine.turnEndReminder(failed, null, answer, user.id))
        coEvery { repository.rules(any()) } returns listOf(rule)
        assertNull(engine.turnEndReminder(failed.dropLast(1), null, answer, user.id))
    }
}
