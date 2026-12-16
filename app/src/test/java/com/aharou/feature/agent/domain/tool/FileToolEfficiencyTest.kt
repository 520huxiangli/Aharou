package com.aharou.feature.agent.domain.tool

import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.editor.EditFileTool
import com.aharou.feature.agent.domain.tool.editor.EditFileTool.EditApplication
import com.aharou.feature.agent.domain.tool.editor.parseFileEdits
import com.aharou.feature.agent.domain.tool.explorer.symbolSearchTokens
import com.aharou.feature.agent.domain.tool.file.parseReadRanges
import com.aharou.feature.agent.domain.tool.file.readRanges
import com.aharou.feature.agent.domain.tool.todo.TodoTool
import com.aharou.feature.agent.domain.workflow.ToolArgumentPrecheck
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class FileToolEfficiencyTest {
    private val editor by lazy {
        EditFileTool(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    }

    private fun patch(body: String) = mapOf("path" to JsonPrimitive("example.kt"), "patch" to JsonPrimitive(body))

    @Test fun clearIsNotMissingAndDoesNotRelaxOtherTools() {
        val todo = TodoTool(mockk())
        val other = object : AgentTool() {
            override val name = "other"
            override val description = "fixture"
            override val parameters = mapOf("items" to ToolParameter("items", ParameterType.ARRAY, "items"))
        }
        val empty = mapOf("items" to JsonArray(emptyList()))
        val calls = listOf(ToolCall("clear", "todo", empty), ToolCall("missing", "todo", emptyMap()),
            ToolCall("other", "other", empty))
        val invalid = ToolArgumentPrecheck.invalidCalls(calls, mapOf("todo" to todo, "other" to other))
        assertEquals(setOf("missing", "other"), invalid.keys)
    }

    private val session = AgentContext(null, null, "/project", null, sessionId = "active")

    @Test fun completedSnapshotClearsOnlyCurrentSessionWithoutWritingRows() = runBlocking {
        val dao = mockk<TodoItemDao>(relaxUnitFun = true)
        coEvery { dao.getBySessionOnce("active") } returns emptyList()
        val items = Json.parseToJsonElement("""[{"subject":"a","status":"completed"},{"subject":"b","status":"completed"}]""")
        val tool = TodoTool(dao)
        val result = tool.executeWithContext(mapOf("items" to items), session) as ToolResult.Success
        assertEquals(JsonPrimitive(2), result.data.jsonObject["cleared_completed"])
        assertEquals(JsonPrimitive(0), result.data.jsonObject["total"])
        coVerify(exactly = 1) { dao.deleteBySession("active") }
        coVerify(exactly = 0) { dao.upsertAll(any()) }
        val clear = tool.executeWithContext(mapOf("items" to JsonArray(emptyList())), session) as ToolResult.Success
        assertNull(clear.data.jsonObject["cleared_completed"])
        coVerify(exactly = 2) { dao.deleteBySession("active") }
    }

    @Test fun mixedTodoSnapshotKeepsCompletedAndDefaultPendingItems() = runBlocking {
        val dao = mockk<TodoItemDao>(relaxUnitFun = true)
        coEvery { dao.getBySessionOnce("active") } returns emptyList()
        val items = Json.parseToJsonElement("""[{"subject":"a","status":"completed"},{"subject":"b"}]""")
        val result = TodoTool(dao).executeWithContext(mapOf("items" to items), session)
        assertTrue(result is ToolResult.Success)
        coVerify { dao.upsertAll(match { rows -> rows.map { it.status } == listOf("COMPLETED", "PENDING") }) }
    }

    @Test fun invalidTodoAfterCompletedItemDoesNotDeleteExistingList() = runBlocking {
        val dao = mockk<TodoItemDao>(relaxed = true)
        val items = Json.parseToJsonElement("""[{"subject":"a","status":"completed"},{"subject":""}]""")
        assertTrue(TodoTool(dao).executeWithContext(mapOf("items" to items), session) is ToolResult.Error)
        coVerify(exactly = 0) { dao.deleteBySession(any()) }
        coVerify(exactly = 0) { dao.upsertAll(any()) }
    }

    @Test fun malformedEntryDoesNotBecomeDeletionOrPartialBatch() {
        val broken = Json.parseToJsonElement("""{"edits":[{"old_string":"a","new_string":"b"},{"old_string":"x"}]}""").jsonObject
        assertNull(parseFileEdits(broken))
        assertNull(parseFileEdits(broken + patch("@@\n-a\n+b")))
        val delete = Json.parseToJsonElement("""{"edits":[{"old_string":"a","new_string":""}]}""").jsonObject
        assertEquals("", requireNotNull(parseFileEdits(delete)).single().newString)
    }

    @Test fun wholeLinePatchPreservesCrlfAndIgnoresPartialMatches() {
        val edits = requireNotNull(parseFileEdits(patch("@@\n-a\n+b\n@@\n-c")))
        val result = editor.applyEdits("aa\r\na\r\nc\r\ntail", edits) as EditApplication.Success
        assertEquals("aa\r\nb\r\ntail", result.content)
        assertEquals(2, result.replacements)
    }

    @Test fun ambiguousOrMissingHunksFailTheWholeEdit() {
        val edits = requireNotNull(parseFileEdits(patch("@@\n-a\n+b\n@@\n-x\n+y")))
        val ambiguous = editor.applyEdits("a\nx\nx", edits) as EditApplication.Failure
        assertEquals("MULTIPLE_MATCHES", ambiguous.code)
        assertTrue(ambiguous.message.contains("matched_lines=2,3"))
        assertEquals("NO_MATCH", (editor.applyEdits("a\nxx", edits) as EditApplication.Failure).code)
        assertNull(parseFileEdits(patch("*** Begin Patch\n*** Update File: other.kt\n@@\n-a\n+b\n*** End Patch")))
    }

    @Test fun rangesMergeAndStopCollectingAfterLastRequestedLine() {
        val ranges = requireNotNull(parseReadRanges("5,2-3,1-2"))
        assertEquals(listOf(1..3, 5..5), ranges)
        val result = readRanges(sequenceOf("a", "b", "c", "d", "e", "extra"), ranges, 20, 100) as ToolResult.Success
        assertEquals(JsonPrimitive("1:a\n2:b\n3:c\n5:e"), result.data.jsonObject["content"])
        assertNull(parseReadRanges("3-1"))
        assertNull(parseReadRanges("0,2"))
    }

    @Test fun truncatedWindowKeepsFirstOmittedLine() {
        val result = readRanges(sequenceOf("a", "b", "c", "d"), listOf(1..4), 1, 100) as ToolResult.Success
        assertEquals(JsonPrimitive(2), result.data.jsonObject["next_start_line"])
        assertEquals(JsonPrimitive("1:a"), result.data.jsonObject["content"])
    }

    @Test fun symbolsAreFixedWordsAndCannotAddOptions() {
        assertEquals(listOf("-F", "-w", "-C", "1", "-e", "A", "-e", "foo", "."), symbolSearchTokens("A, foo,A"))
        assertEquals(listOf("-F", "-w", "-C", "4", "-e", "foo", "."), symbolSearchTokens("foo", 4))
        assertEquals("0", requireNotNull(symbolSearchTokens("foo", 0))[3])
        assertNull(symbolSearchTokens("foo", -1))
        assertNull(symbolSearchTokens("a,--hidden"))
        assertNull(symbolSearchTokens("a,"))
    }
}
