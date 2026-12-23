package com.aharou.feature.agent.domain.tool.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.ToolStreamEvent
import com.aharou.feature.terminal.domain.RunState
import com.aharou.feature.terminal.domain.TabInfo
import com.aharou.feature.terminal.domain.TerminalSessionProvider
import com.aharou.feature.terminal.domain.TerminalTab
import com.aharou.feature.terminal.domain.toTabInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionToolOwnershipTest {
    private val caller = AgentContext(null, null, "/here", null, sessionId = "current")
    private val provider = mockk<TerminalSessionProvider>()
    private val tool = TerminalSessionTool(provider, TerminalOutputCursor())
    private val shared = TabInfo("term-1", "test", true, true, null, workspacePath = "/elsewhere",
        createdByAgent = true, sourceSessionId = "other")
    private val manual = TabInfo("term-2", "user", false, true, null, createdByAgent = false)
    private val send = mapOf("action" to JsonPrimitive("send"), "tab_id" to JsonPrimitive(shared.id),
        "input" to JsonPrimitive("text"))

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.v(any(), any()) } returns Unit
        every { provider.listTabs() } returns listOf(shared, manual)
        every { provider.getTabOutput(shared.id) } returns "result"
        every { provider.sendInput(shared.id, "text", true) } returns true
    }

    @After fun tearDown() {
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    private fun ToolResult.data() = (this as ToolResult.Success).data

    @Test fun summaryPreservesRealCreator() {
        val tab = TerminalTab(shared.id, shared.title, mockk(), true, null, createdByAgent = true,
            sourceSessionId = "other", runState = RunState.Running)
        assertEquals(true, tab.toTabInfo().createdByAgent)
        assertEquals("other", tab.toTabInfo().sourceSessionId)
    }

    @Test fun bothSendPathsWarnButPreserveDeltaAndStillSend() = runTest {
        val first = tool.executeWithContext(send, caller).data().jsonObject
        val second = (tool.executeStream(send, caller).last() as ToolStreamEvent.Completed).result.data().jsonObject
        for (result in listOf(first, second)) {
            val note = result.getValue("note").jsonPrimitive.content
            assertTrue(note.contains("其他会话"))
            assertTrue(note.contains("/elsewhere"))
        }
        assertEquals(JsonPrimitive("result"), first["output"])
        assertEquals(JsonPrimitive(""), second["output"])
        verify(exactly = 2) { provider.sendInput(shared.id, "text", true) }
    }

    @Test fun sameOwnerNeedsNoWarningAndMissingOriginIsNotManual() = runTest {
        every { provider.listTabs() } returns listOf(shared.copy(workspacePath = "/here", sourceSessionId = "current"))
        assertFalse("note" in tool.executeWithContext(send, caller).data().jsonObject)
        every { provider.listTabs() } returns listOf(shared.copy(sourceSessionId = null, workspacePath = null))
        val note = tool.executeWithContext(send, caller).data().jsonObject.getValue("note").jsonPrimitive.content
        assertTrue(note.contains("来源会话未知"))
        assertFalse(note.contains("其他会话"))
        assertFalse(note.contains("用户交互"))
    }

    @Test fun streamingKeyStillReachesManualTab() = runTest {
        every { provider.writeBytesToTab(manual.id, 3) } returns true
        val args = mapOf("action" to JsonPrimitive("key"), "tab_id" to JsonPrimitive(manual.id), "key" to JsonPrimitive("ctrl+c"))
        val result = (tool.executeStream(args, caller).last() as ToolStreamEvent.Completed).result
        assertTrue(result.data().jsonPrimitive.content.contains("用户交互"))
        verify(exactly = 1) { provider.writeBytesToTab(manual.id, 3) }
    }

    @Test fun batchCloseUsesPreCloseOwnershipAndKeepsMissingAndDeduplication() = runTest {
        every { provider.closeTab(any()) } answers { firstArg<String>() != "missing" }
        val args = mapOf("action" to JsonPrimitive("close"), "tab_id" to JsonPrimitive(shared.id),
            "tab_ids" to JsonPrimitive("term-1,term-2,missing"))
        val result = (tool.executeStream(args, caller).last() as ToolStreamEvent.Completed).result
        val text = result.data().jsonPrimitive.content
        assertTrue(text.contains("其他会话"))
        assertTrue(text.contains("/elsewhere"))
        assertTrue(text.contains("用户交互"))
        assertTrue(text.contains("未找到：missing"))
        verify(exactly = 1) { provider.closeTab(shared.id) }
        verify(exactly = 1) { provider.closeTab(manual.id) }
    }
}
