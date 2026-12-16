package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.modelToolResultText
import com.aharou.feature.agent.domain.tool.subagent.pipelineInputs
import com.aharou.feature.agent.domain.tool.toTransportString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class TurnEfficiencyTest {
    private fun read(id: String, path: String = "a.kt") = ToolCall(id, "readFile",
        mapOf("path" to JsonPrimitive(path), "tool_title" to JsonPrimitive(id)))

    private fun pair(id: String, raw: String, path: String = "a.kt") = listOf(
        AgentMessage.AssistantMessage(content = "", toolCalls = listOf(read(id, path))),
        AgentMessage.ToolResultMessage(id, "readFile", raw)
    )

    private val raw = ToolResult.Success(buildJsonObject { put("content", "x".repeat(2048)) }).toTransportString()

    @Test fun onlyIdenticalLargeReadsWithinOneTurnAreReferenced() {
        val history = pair("one", raw) + pair("two", raw)
        val result = compactRepeatedReads(history)
        assertSame(history[1], result[1])
        val repeated = result.last() as AgentMessage.ToolResultMessage
        assertTrue(repeated.modelResult.orEmpty().contains("one"))
        assertEquals(raw, repeated.result)
        assertNull((history.last() as AgentMessage.ToolResultMessage).modelResult)
        val nextTurn = pair("one", raw) + AgentMessage.UserMessage(content = "next") + pair("two", raw)
        assertSame(nextTurn, compactRepeatedReads(nextTurn))
    }

    @Test fun changedReadsAndNotificationsRemainComplete() {
        val changed = pair("a", raw) + pair("b", raw.replace("xxx", "yyy")) + pair("c", raw, "b.kt")
        assertSame(changed, compactRepeatedReads(changed))
        val notified = raw.dropLast(1) + ",\"notifications\":[{}]}"
        val messages = pair("a", notified) + pair("b", notified)
        assertSame(messages, compactRepeatedReads(messages))
    }

    private fun search(id: String, elapsed: Int, query: String = "Foo", content: String = "x".repeat(1500),
                       truncated: Boolean = false): List<AgentMessage> {
        val call = ToolCall(id, "search", mapOf("symbols" to JsonPrimitive(query), "tool_title" to JsonPrimitive(id)))
        val data = buildJsonObject {
            put("content", content)
            put("matches", 1)
            put("truncated", truncated)
            put("elapsed_ms", elapsed)
            put("backend", "rg")
        }
        return listOf(AgentMessage.AssistantMessage(content = "", toolCalls = listOf(call)),
            AgentMessage.ToolResultMessage(id, "search", ToolResult.Success(data).toTransportString()))
    }

    @Test fun searchTimingDoesNotInvalidateIdenticalResultsOrRewriteHistory() {
        val source = search("a", 2) + search("b", 100) + search("c", 301)
        val projected = compactRepeatedReads(source)
        for (index in listOf(3, 5)) {
            val repeated = projected[index] as AgentMessage.ToolResultMessage
            val original = source[index] as AgentMessage.ToolResultMessage
            assertEquals("""{"unchanged_since_read":"a"}""", repeated.modelResult)
            assertEquals(original.result, repeated.result)
            assertNull(original.modelResult)
        }
    }

    @Test fun changedQueriesSourceTimingTextAndUserTurnsStaySeparate() {
        val first = search("a", 1)
        val prefix = "x".repeat(1400) + " elapsed_ms="
        for (history in listOf(
            first + search("b", 2, query = "Bar"),
            search("a", 1, content = prefix + "1") + search("b", 2, content = prefix + "2"),
            first + AgentMessage.UserMessage(content = "next") + search("b", 2),
            search("a", 2, truncated = true) + search("b", 2, truncated = true),
            first + search("b", 2, truncated = true) + search("c", 3)
        )) assertSame(history, compactRepeatedReads(history))
    }

    @Test fun countsExcludeTitlesAndLogNoArguments() {
        val stats = TurnEfficiency()
        stats.started(listOf(read("first"), read("second"), read("third", "b.kt")))
        stats.finished(1, 37L)
        val fields = stats.fields().toMap()
        assertEquals(3, fields["readCalls"])
        assertEquals(1, fields["repeatReadCalls"])
        assertEquals(37L, fields["toolBatchMs"])
        assertEquals(1, fields["toolErrors"])
        assertFalse(fields.toString().contains("a.kt"))
    }

    @Test fun upstreamEvidenceIsSharedWithoutLosingAttribution() {
        val inputs = pipelineInputs(linkedSetOf("first", "second"), mapOf("first" to "evidence", "second" to "evidence"))
        assertEquals(2, inputs.split("evidence").size)
        assertTrue(inputs.contains("first") && inputs.contains("second"))
    }

    @Test fun mismatchedWriteDoesNotClaimVerifiedSuccess() {
        val json = """{"status":"success","data":{"path":"test.kt","write_verification":"mismatch"}}"""
        val projected = requireNotNull(modelToolResultText("editFile", json))
        assertTrue(projected.contains("mismatch"))
        assertFalse(projected.contains("successfully"))
    }

    @Test fun reportIsNotEchoedButOutputAndNotificationsSurvive() {
        val json = """{"status":"success","data":{"state":"done","outputs":{"a":"result"},"report":"report-id","message":"ok\nreport-id\ndone"},"notifications":[{"kind":"event"}]}"""
        val projected = requireNotNull(modelToolResultText("task", json))
        assertEquals(2, projected.split("report-id").size)
        assertTrue(projected.contains("result") && projected.contains("event"))
    }
}
