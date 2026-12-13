package com.aharou.feature.workspace.domain

import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.flowOf

class DelegatingFileAccessTest {
    private val mode = ExecutionModeHolder()
    private val resolver = mockk<ContainerProfileResolver>()
    private val local = mockk<LocalFileAccess>()
    private val remote = mockk<RemoteSftpFileAccess>()
    private val workspaces = mockk<WorkspaceRepository> { every { treeAccess(any()) } returns null }

    /** 连接构造时会采集通道上限设置，给个固定值免得后台协程拿到空答案。 */
    private fun stubSettings(): ContainerSettingsRepository =
        mockk { every { sftpChannelLimitFlow } returns flowOf(3) }

    @Test fun remoteWorkspaceBindsBothLegsAndKeepsSafeWrapper() {
        val boundLocal = mockk<FileAccessProvider>()
        val boundRemote = mockk<FileAccessProvider>()
        every { local.forWorkspace("/a") } returns boundLocal
        every { remote.forWorkspace("/a") } returns boundRemote
        every { resolver.forWorkspace("/a") } returns ContainerProfile.BUILTIN_ALPINE.copy(mode = ExecutionMode.REMOTE_SSH)
        every { boundRemote.readFile("~/workspace/file") } returns "workspace a"
        val access = DelegatingFileAccess(mode, resolver, local, remote, workspaces).forWorkspace("/a")
        mode.setMode(ExecutionMode.LOCAL_PROOT)
        every { resolver.forWorkspace("/a") } returns ContainerProfile.BUILTIN_ALPINE
        assertEquals("workspace a", access.readFile("~/workspace/file"))
        verify(exactly = 1) { local.forWorkspace("/a") }
        verify(exactly = 1) { remote.forWorkspace("/a") }
        val remoteLeg = DelegatingFileAccess::class.java.getDeclaredField("remoteLeg").apply { isAccessible = true }
        assertTrue(remoteLeg.get(access) is SafeFileAccessProvider)
    }

    @Test fun localWorkspaceStillUsesBoundLocalLeg() {
        val boundLocal = mockk<FileAccessProvider>()
        every { local.forWorkspace("/a") } returns boundLocal
        every { remote.forWorkspace("/a") } returns mockk<FileAccessProvider>()
        every { resolver.forWorkspace("/a") } returns ContainerProfile.BUILTIN_ALPINE
        every { boundLocal.readFile("~/workspace/file") } returns "local a"
        mode.setMode(ExecutionMode.REMOTE_SSH)
        val access = DelegatingFileAccess(mode, resolver, local, remote, workspaces).forWorkspace("/a")
        every { resolver.forWorkspace("/a") } returns ContainerProfile.BUILTIN_ALPINE.copy(mode = ExecutionMode.REMOTE_SSH)
        assertEquals("local a", access.readFile("~/workspace/file"))
    }

    @Test fun localBindingDoesNotRequireSshConfiguration() {
        val connection = RemoteSshConnection(mockk(), mockk(), mockk(), mockk(), stubSettings())
        val remoteWithoutConfiguration = RemoteSftpFileAccess(connection, mockk<WorkspaceRepository>())
        val boundLocal = mockk<FileAccessProvider>()
        every { local.forWorkspace("/local/a") } returns boundLocal
        every { boundLocal.readFile("~/workspace/file") } returns "local only"
        every { resolver.forWorkspace("/local/a") } returns ContainerProfile.BUILTIN_ALPINE
        val access = DelegatingFileAccess(mode, resolver, local, remoteWithoutConfiguration, workspaces).forWorkspace("/local/a")
        assertEquals("local only", access.readFile("~/workspace/file"))
    }

    @Test fun boundTreeDoesNotFollowWorkspaceSwitchOrFallBackWhenRevoked() {
        val tree = mockk<SafTreeFileAccess>()
        val boundLocal = mockk<FileAccessProvider>()
        every { local.forWorkspace("/a") } returns boundLocal
        every { remote.forWorkspace("/a") } returns mockk<FileAccessProvider>()
        every { resolver.forWorkspace("/a") } returns ContainerProfile.BUILTIN_ALPINE
        every { workspaces.treeAccess("/a") } returns tree
        every { tree.handles("~/workspace/file") } returns true
        every { tree.handles("/etc/other") } returns false
        every { tree.readFile("~/workspace/file") } returns "tree a"
        val access = DelegatingFileAccess(mode, resolver, local, remote, workspaces).forWorkspace("/a")
        every { workspaces.currentPath() } returns "/b"
        assertEquals("tree a", access.readFile("~/workspace/file"))
        val mixed = runCatching { access.move("~/workspace/file", "/etc/other") }
        assertTrue(mixed.exceptionOrNull() is IllegalArgumentException)
        every { tree.readFile(any()) } throws SecurityException()
        assertTrue(runCatching { access.readFile("~/workspace/file") }.exceptionOrNull() is SecurityException)
        verify(exactly = 0) { boundLocal.readFile(any()) }
    }

    @Test fun blankWorkspaceKeepsUnboundAccessor() {
        val access = DelegatingFileAccess(mode, resolver, local, remote, workspaces)
        assertSame(access, access.forWorkspace(" "))
    }
}
