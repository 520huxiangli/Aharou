package com.aharou.feature.agent.domain.tool.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.ToolStreamEvent
import com.aharou.feature.terminal.domain.TerminalSessionProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExecuteCommandToolBackgroundTest {
    private val provider = mockk<TerminalSessionProvider>()
    private val tool = ExecuteCommandTool(mockk(), mockk(), provider, mockk(), mockk())
    private val args = mapOf("command" to JsonPrimitive("pwd"), "background" to JsonPrimitive(true))
    private val context = AgentContext(null, null, "/work/a", null, sessionId = "session-a")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        coEvery { provider.startBackgroundCommand(any(), any(), any(), any(), any()) } returns "term-1"
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    @Test
    fun backgroundCommandNotifiesItsSourceSession() = runTest {
        assertTrue(tool.executeWithContext(args, context) is ToolResult.Success)
        coVerify(exactly = 1) { provider.startBackgroundCommand("pwd", "pwd", true, "session-a", "/work/a") }
    }

    @Test
    fun streamedCommandNotifiesItsOwnSessionAndWorkspace() = runTest {
        val other = context.copy(projectRoot = "/work/b", sessionId = "session-b")
        val event = tool.executeStream(args, other).single()
        assertTrue(event is ToolStreamEvent.Completed && event.result is ToolResult.Success)
        coVerify(exactly = 1) { provider.startBackgroundCommand("pwd", "pwd", true, "session-b", "/work/b") }
    }
}
