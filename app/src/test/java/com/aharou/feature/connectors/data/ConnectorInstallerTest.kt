package com.aharou.feature.connectors.data

import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.mcp.McpScope
import com.aharou.feature.agent.domain.mcp.McpServerConfig
import com.aharou.feature.agent.domain.mcp.McpServerEntry
import com.aharou.feature.connectors.domain.Connector
import com.aharou.feature.connectors.domain.ConnectorAuth
import com.aharou.feature.vault.VaultRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.flow.emptyFlow
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorInstallerTest {
    private val repository = spyk(McpConfigRepository(
        mockk(), mockk(relaxed = true), mockk(),
        mockk {
            every { watchAicode() } returns emptyFlow()
            every { watchWorkspace(any()) } returns emptyFlow()
        }, mockk()
    ))
    private val manager = mockk<McpManager>(relaxed = true)
    private val vault = mockk<VaultRepository>(relaxed = true)
    private val installer = ConnectorInstaller(repository, manager, vault)
    private val connector = Connector("demo", "Demo", "dev", "https://example.invalid/mcp", auth = ConnectorAuth("key"))
    private val previous = McpServerConfig(connector.id, url = connector.url, disabledTools = setOf("hidden"))

    private fun stubWrite(scope: McpScope, saved: Boolean) {
        coEvery { repository.findEntry(connector.id) } returns McpServerEntry(previous, scope)
        when (scope) {
            McpScope.GLOBAL -> {
                coEvery { repository.getGlobalServers() } returns listOf(previous)
                coEvery { repository.setGlobalServers(any()) } returns saved
            }
            McpScope.PROJECT -> {
                coEvery { repository.getProjectServers(any()) } returns listOf(previous)
                coEvery { repository.setProjectServers(any(), any()) } returns saved
            }
        }
    }

    private suspend fun expectWriteFailure(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is ConnectorInstaller.ConfigWriteFailed)
    }

    @Test fun `全局与项目写失败均保留原凭据和连接`() = runTest {
        for (scope in McpScope.entries) {
            stubWrite(scope, saved = false)
            expectWriteFailure { installer.remove(connector.id) }
            expectWriteFailure { installer.setEnabled(connector.id, false, scope) }
            expectWriteFailure { installer.installOpen(connector) }
            expectWriteFailure { installer.installOAuth(connector) }
            expectWriteFailure { installer.installWithUrl(connector, connector.url) }
            expectWriteFailure { installer.installWithKey(connector, "fixture") }
            expectWriteFailure { installer.installDevice(connector, "fixture") }
        }
        coVerify(exactly = 7) { repository.setGlobalServers(any()) }
        coVerify(exactly = 7) { repository.setProjectServers(any(), any()) }
        coVerify(exactly = 0) { manager.reloadServer(any()) }
        coVerify(exactly = 0) { manager.removeServer(any()) }
        verify(exactly = 0) { vault.delete(any()) }
        verify(exactly = 0) { vault.set(any(), any()) }
    }

    @Test fun `项目配置写入成功才更新凭据并重连`() = runTest {
        stubWrite(McpScope.PROJECT, saved = true)
        val entry = installer.installWithKey(connector, " fixture ")
        assertEquals(McpScope.PROJECT, entry.scope)
        assertEquals(previous.disabledTools, entry.server.disabledTools)
        val header = entry.server.headers.getValue("Authorization")
        assertEquals(connector.vaultName, VaultRepository.PLACEHOLDER_REGEX.matchEntire(header)?.groupValues?.get(1))
        coVerifyOrder {
            repository.setProjectServers(listOf(entry.server), any())
            vault.set(connector.vaultName, "fixture")
            manager.reloadServer(connector.id)
        }
    }

    @Test fun `全局移除保存后才清理凭据和断开`() = runTest {
        stubWrite(McpScope.GLOBAL, saved = true)
        installer.remove(connector.id)
        coVerifyOrder {
            repository.setGlobalServers(emptyList())
            vault.delete(connector.vaultName)
            manager.removeServer(connector.id)
        }
    }
}
