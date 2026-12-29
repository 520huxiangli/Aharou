package com.aharou.feature.connectors.presentation

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpScope
import com.aharou.feature.agent.domain.mcp.McpServerStatus
import com.aharou.feature.agent.domain.mcp.McpServerConfig
import com.aharou.feature.agent.domain.mcp.McpServerEntry
import com.aharou.feature.agent.domain.mcp.McpToolDescriptor
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.mcp.McpClient
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.Workspace
import kotlinx.coroutines.flow.MutableStateFlow
import io.mockk.coVerify
import com.aharou.feature.connectors.data.ConnectorInstaller
import com.aharou.feature.connectors.domain.Connector
import com.aharou.feature.connectors.domain.ConnectorAuth
import com.aharou.feature.connectors.domain.ConnectorCatalog
import com.aharou.feature.connectors.domain.ConnectorLibrary
import com.aharou.feature.credentials.data.remote.GitHubDeviceCode
import com.aharou.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.aharou.feature.credentials.data.remote.GitHubTokenPollResult
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorsViewModelTest {
    @Test fun `配置和连接状态不同步时不误报已连接`() {
        val connected = McpServerStatus.State.CONNECTED
        assertEquals(ConnectorFilter.ABSENT, connectorFilter(null, connected))
        assertEquals(ConnectorFilter.DISABLED, connectorFilter(false, connected))
        assertEquals(ConnectorFilter.ENABLED, connectorFilter(true, null))
        assertEquals(ConnectorFilter.CONNECTING, connectorFilter(true, McpServerStatus.State.CONNECTING))
        assertEquals(ConnectorFilter.FAILED, connectorFilter(true, McpServerStatus.State.FAILED))
        assertEquals(ConnectorFilter.CONNECTED, connectorFilter(true, connected))
    }

    @Test fun `工具过滤和单项重连不跨工作区`() = runTest {
        val context = mockk<Context>()
        val config = mockk<McpConfigRepository>()
        val manager = mockk<McpManager>()
        val client = mockk<McpClient>()
        val workspaces = mockk<WorkspaceRepository>()
        val workspace = mockk<Workspace>()
        val entry = McpServerEntry(McpServerConfig(name = "demo", disabledTools = setOf("hidden")), McpScope.PROJECT)
        every { workspace.path } returns "/a"
        every { workspaces.current } returns MutableStateFlow<Workspace?>(workspace)
        every { config.effectiveEntriesFlow } returns emptyFlow()
        every { manager.activeWorkspacePath } returns "/a"
        every { manager.statusesFor("/a") } returns listOf(McpServerStatus("demo", McpServerStatus.State.CONNECTED))
        every { manager.clientFor("demo", "/a") } returns client
        every { client.isOpen } returns true
        every { client.tools } returns listOf(McpToolDescriptor("visible"), McpToolDescriptor("hidden"))
        every { context.getString(R.string.mcp_connection_failed) } returns "failed"
        coEvery { manager.reloadServerStatus("/a", "demo") } returns McpServerStatus("demo", McpServerStatus.State.FAILED)
        mockkObject(ConnectorLibrary)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            every { ConnectorLibrary.load(context) } returns ConnectorCatalog()
            val vm = ConnectorsViewModel(context, mockk(), mockk(), config, manager, workspaces)
            try {
                assertEquals(listOf("visible"), vm.tools("/a", entry).map { it.name })
                assertEquals(emptyList<McpToolDescriptor>(), vm.tools("/b", entry))
                vm.reconnect("/b", "demo")
                vm.reconnect("/a", "demo")
                assertEquals("failed", vm.error.filterNotNull().first())
                coVerify(exactly = 1) { manager.reloadServerStatus("/a", "demo") }
                coVerify(exactly = 0) { manager.reloadServerStatus("/b", any()) }
            } finally {
                vm.viewModelScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
            unmockkObject(ConnectorLibrary)
        }
    }

    @Test fun `保存失败中止授权并向管理页与设备码弹窗反馈`() = runTest {
        val context = mockk<Context>()
        every { context.getString(R.string.file_save_failed_toast) } returns "save-error"
        val connector = Connector("demo", "Demo", "dev", "https://example.invalid/mcp", auth = ConnectorAuth("device"))
        val installer = mockk<ConnectorInstaller>()
        val repository = mockk<McpConfigRepository>()
        every { repository.effectiveEntriesFlow } returns emptyFlow()
        coEvery { installer.installOAuth(connector) } throws ConnectorInstaller.ConfigWriteFailed()
        coEvery { installer.setEnabled(connector.id, false, McpScope.PROJECT) } throws ConnectorInstaller.ConfigWriteFailed()
        coEvery { installer.remove(connector.id) } throws ConnectorInstaller.ConfigWriteFailed()
        coEvery { installer.installDevice(connector, any()) } throws ConnectorInstaller.ConfigWriteFailed()
        val device = mockk<GitHubDeviceFlowClient>()
        coEvery { device.requestDeviceCode(any()) } returns GitHubDeviceCode("device", "user", "", 600, 1)
        coEvery { device.pollAccessToken(any(), any()) } returns GitHubTokenPollResult.Success("fixture", "")
        mockkObject(ConnectorLibrary)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            every { ConnectorLibrary.load(context) } returns ConnectorCatalog()
            val model = ConnectorsViewModel(context, installer, device, repository, mockk(), mockk())
            try {
                assertNull(model.prepareOAuth(connector))
                assertEquals("save-error", model.error.value)
                model.consumeError()
                model.setEnabled(connector.id, false, McpScope.PROJECT)
                assertEquals("save-error", model.error.filterNotNull().first())
                model.consumeError()
                model.remove(connector.id)
                assertEquals("save-error", model.error.filterNotNull().first())
                model.beginDeviceAuth(connector)
                assertEquals(
                    ConnectorsViewModel.DeviceAuthUi.Failed("save-error"),
                    model.deviceAuth.first {
                        it is ConnectorsViewModel.DeviceAuthUi.Failed || it == ConnectorsViewModel.DeviceAuthUi.Success
                    }
                )
            } finally {
                model.viewModelScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
            unmockkObject(ConnectorLibrary)
        }
    }
}
