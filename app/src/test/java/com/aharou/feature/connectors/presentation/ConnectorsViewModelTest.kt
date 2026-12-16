package com.aharou.feature.connectors.presentation

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpScope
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorsViewModelTest {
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
            val model = ConnectorsViewModel(context, installer, device, repository)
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
            Dispatchers.resetMain()
            unmockkObject(ConnectorLibrary)
        }
    }
}
