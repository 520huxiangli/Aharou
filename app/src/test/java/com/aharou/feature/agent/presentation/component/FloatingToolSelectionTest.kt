package com.aharou.feature.agent.presentation.component

import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.RunningToolOutput
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingToolSelectionTest {
    private fun tools(range: IntRange) = range.map { AgentUIMessage("t$it", MessageRole.TOOL, "done") }

    @Test
    fun followsNewestEightToolsIgnoringOtherMessages() {
        val input = tools(1..10) + AgentUIMessage("a", MessageRole.ASSISTANT, "answer")
        val window = FloatingToolSelection(input, null)
        assertEquals((3..10).map { "t$it" }, window.pages.map { it.id })
        assertEquals("t10", window.pages[window.selectedIndex].id)
    }

    @Test
    fun pinTracksIdAndUpdatedContentWhenWindowSlides() {
        val original = FloatingToolSelection(tools(1..8), null)
        val pinned = original.pinForPage(4)
        val updated = tools(2..9).map { if (it.id == "t5") it.copy(content = "finished") else it }
        val window = FloatingToolSelection(updated, pinned)
        assertEquals(3, window.selectedIndex)
        assertEquals("t5", window.pages[window.selectedIndex].id)
        assertEquals("finished", window.pages[window.selectedIndex].content)
    }

    @Test
    fun evictedPinUsesOneSlotUntilExplicitReturnToLatest() {
        val pin = FloatingToolSelection(tools(1..8), null).pinForPage(1)
        val window = FloatingToolSelection(tools(20..30), pin)
        assertEquals(0, window.selectedIndex)
        assertEquals(listOf("t2") + (24..30).map { "t$it" }, window.pages.map { it.id })
        val released = window.pinForPage(window.pages.lastIndex)
        assertNull(released)
        val following = FloatingToolSelection(tools(20..31), released)
        assertEquals("t31", following.pages[following.selectedIndex].id)
    }

    @Test
    fun summaryIgnoresOutputAndArgumentsButTracksIdsAndActiveTool() {
        val first = RunningToolOutput("a", "one", "Bash")
        val next = first.copy(text = "one two", toolArgs = "updated")
        val initial = runningToolSummary(listOf(first))
        assertEquals(initial, runningToolSummary(listOf(next)))
        assertNotEquals(initial, runningToolSummary(listOf(next.copy(messageId = "b"))))
        assertNotEquals(initial, runningToolSummary(listOf(next.copy(toolName = "browser"))))
        assertEquals(setOf("a", "b"), runningToolSummary(listOf(first, next.copy(messageId = "b"))).messageIds)
    }

    @Test
    fun readAloudRelaysAccumulatedTextAndFinishesOnClear() = runTest {
        val events = mutableListOf<String>()
        relayReadAloudStream(flowOf("a", "ab", null, "c", " "), { events += it }, { events += "end" })
        assertEquals(listOf("a", "ab", "end", "c", "end"), events)
    }
}
