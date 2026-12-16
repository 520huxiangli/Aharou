package com.aharou.feature.terminal.domain

import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test

class TerminalProfileTest {
    @Test fun `交互终端使用准备时的容器`() = runTest {
        checkLaunch("/current") { createInteractiveTab() }
    }

    @Test fun `后台命令使用发起工作区准备时的容器`() = runTest {
        checkLaunch("/request") { startBackgroundCommand("pwd", null, false, "session", "/request") }
    }

    @Test fun `插件终端使用准备时的容器`() = runTest {
        checkLaunch("/current") { startPluginCommand("pwd", null, "plugin") }
    }

    private suspend fun checkLaunch(workspace: String, start: suspend TerminalSessionManager.() -> String) {
        val engine = mockk<LinuxContainerEngine>()
        val repository = mockk<WorkspaceRepository>()
        every { repository.currentPath() } returns "/current"
        val prepared = ContainerProfile.BUILTIN_ALPINE.copy(id = "prepared", shellPath = "/bin/bash")
        var selected = prepared
        every { engine.profileForTerminal(workspace) } answers { selected }
        coEvery { engine.ensureInstalledFor(prepared) } answers { selected = ContainerProfile.BUILTIN_ALPINE }
        every { engine.isInstalledFor(prepared) } returns true
        every { engine.defaultShellFor(prepared) } returns "/bin/bash"
        val stopBeforePty = AssertionError("stop before PTY")
        every { engine.buildProotInvocation(any(), workspace, match { it === prepared }) } throws stopBeforePty
        val manager = TerminalSessionManager(mockk(), engine, repository, mockk())

        assertSame(stopBeforePty, runCatching { manager.start() }.exceptionOrNull())
        coVerify(exactly = 1) { engine.ensureInstalledFor(prepared) }
        verify(exactly = 1) { engine.profileForTerminal(workspace) }
        verify(exactly = 0) { engine.buildProotInvocation(any(), any()) }
    }
}
