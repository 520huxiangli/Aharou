package com.aharou.feature.connectors.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.mcp.McpScope
import com.aharou.feature.agent.domain.mcp.McpServerEntry
import com.aharou.feature.agent.domain.mcp.McpServerStatus
import com.aharou.feature.agent.domain.mcp.McpToolDescriptor
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.connectors.data.ConnectorInstaller
import com.aharou.feature.connectors.domain.Connector
import com.aharou.feature.connectors.domain.ConnectorLibrary
import com.aharou.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.aharou.feature.credentials.data.remote.GitHubTokenPollResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 连接器目录页的状态：清单（本地 assets）+ 已生效的 MCP 条目（判定「已接入」）。 */
@HiltViewModel
class ConnectorsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val installer: ConnectorInstaller,
    private val deviceFlowClient: GitHubDeviceFlowClient,
    configRepository: McpConfigRepository,
    private val manager: McpManager,
    private val workspaces: WorkspaceRepository,
) : ViewModel() {

    val catalog: List<Connector> = ConnectorLibrary.load(context).connectors

    val statuses get() = manager.statuses

    val workspace get() = workspaces.current

    fun activeIn(projectRoot: String): Boolean = projectRoot.isNotBlank() &&
        workspaces.current.value?.path == projectRoot && manager.activeWorkspacePath == projectRoot

    fun tools(root: String, entry: McpServerEntry): List<McpToolDescriptor> {
        if (!activeIn(root) || !entry.server.enabled) return emptyList()
        val name = entry.server.name
        if (manager.statusesFor(root).none { it.name == name && it.state == McpServerStatus.State.CONNECTED }) return emptyList()
        val client = manager.clientFor(name, root)?.takeIf { it.isOpen } ?: return emptyList()
        return client.tools.filterNot { it.name in entry.server.disabledTools }
    }

    private val _reconnecting = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val reconnecting = _reconnecting.asStateFlow()

    fun reconnect(root: String, name: String) {
        val key = root to name
        if (!activeIn(root) || key in _reconnecting.value) return
        _reconnecting.value += key
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { manager.reloadServerStatus(root, name) }
                if (activeIn(root)) _error.value = if (result?.state == McpServerStatus.State.CONNECTED) null
                    else context.getString(R.string.mcp_connection_failed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (activeIn(root)) _error.value = context.getString(R.string.mcp_connection_failed)
            } finally {
                _reconnecting.value -= key
            }
        }
    }

    val installed: StateFlow<List<McpServerEntry>?> = configRepository.effectiveEntriesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), null)

    /** 上一次接入失败的说明；接入走的是凭据库与配置文件，两者都可能抛（如 VaultError），不能不吭声。 */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun consumeError() {
        _error.value = null
    }

    fun installOpen(connector: Connector) = connect {
        installer.installOpen(connector)
    }

    fun installWithKey(connector: Connector, key: String) = connect {
        installer.installWithKey(connector, key)
    }

    fun installWithUrl(connector: Connector, url: String) = connect {
        installer.installWithUrl(connector, url)
    }

    /** OAuth 首步：先落一条配置（授权流程按 server 名更新已有 oauth 块），再把条目交给授权面板。 */
    suspend fun prepareOAuth(connector: Connector): McpServerEntry? =
        perform { installer.installOAuth(connector) }

    /**
     * 设备码登录的界面状态。
     *
     * 用 sealed 而不是几个布尔：轮询只允许停在其中一个阶段，多个布尔能拼出「既在等又已失败」这种没法渲染的组合。
     */
    sealed interface DeviceAuthUi {
        data object Idle : DeviceAuthUi
        /** [userCode] 为空表示还在向服务端申请码。 */
        data class Waiting(val userCode: String, val verificationUri: String) : DeviceAuthUi
        data object Success : DeviceAuthUi
        data class Failed(val message: String) : DeviceAuthUi
    }

    private val _deviceAuth = MutableStateFlow<DeviceAuthUi>(DeviceAuthUi.Idle)
    val deviceAuth: StateFlow<DeviceAuthUi> = _deviceAuth.asStateFlow()
    private var deviceJob: Job? = null
    private var deviceConnector: Connector? = null

    /** 开始设备码登录：申请码 → 轮询 → 成功后写配置并重连。 */
    fun beginDeviceAuth(connector: Connector) {
        deviceJob?.cancel()
        deviceConnector = connector
        _deviceAuth.value = DeviceAuthUi.Waiting("", "")
        deviceJob = viewModelScope.launch {
            val clientId = connector.auth.clientId.orEmpty()
            val code = runCatching { deviceFlowClient.requestDeviceCode(clientId) }.getOrElse { error ->
                _deviceAuth.value = DeviceAuthUi.Failed(error.message ?: "")
                return@launch
            }
            _deviceAuth.value = DeviceAuthUi.Waiting(code.userCode, code.verificationUri)
            var intervalMs = code.intervalSeconds.coerceAtLeast(1) * 1000L
            val deadline = System.currentTimeMillis() + code.expiresInSeconds * 1000L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(intervalMs)
                val polled = runCatching { deviceFlowClient.pollAccessToken(code.deviceCode, clientId) }
                    .getOrNull() ?: continue
                when (polled) {
                    is GitHubTokenPollResult.Success -> {
                        val saved = runCatching {
                            withContext(Dispatchers.IO) { installer.installDevice(connector, polled.accessToken) }
                        }
                        _deviceAuth.value = saved.fold(
                            onSuccess = { DeviceAuthUi.Success },
                            onFailure = { DeviceAuthUi.Failed(errorMessage(it)) }
                        )
                        return@launch
                    }
                    GitHubTokenPollResult.SlowDown -> intervalMs += 5_000L
                    GitHubTokenPollResult.Expired -> {
                        _deviceAuth.value = DeviceAuthUi.Failed("设备码已过期")
                        return@launch
                    }
                    GitHubTokenPollResult.Denied -> {
                        _deviceAuth.value = DeviceAuthUi.Failed("授权被拒绝")
                        return@launch
                    }
                    is GitHubTokenPollResult.Error -> {
                        _deviceAuth.value = DeviceAuthUi.Failed(polled.code)
                        return@launch
                    }
                    GitHubTokenPollResult.Pending -> Unit
                }
            }
            _deviceAuth.value = DeviceAuthUi.Failed("设备码已过期")
        }
    }

    fun cancelDeviceAuth() {
        deviceJob?.cancel()
        deviceJob = null
        deviceConnector = null
        _deviceAuth.value = DeviceAuthUi.Idle
    }

    fun setEnabled(name: String, enabled: Boolean, scope: McpScope) = connect {
        installer.setEnabled(name, enabled, scope)
    }

    fun remove(name: String) = connect { installer.remove(name) }

    private fun connect(block: suspend () -> Unit) {
        viewModelScope.launch { perform(block) }
    }

    private suspend fun <T> perform(block: suspend () -> T): T? = try {
        withContext(Dispatchers.IO) { block() }.also { _error.value = null }
    } catch (e: Exception) {
        _error.value = errorMessage(e)
        null
    }

    private fun errorMessage(error: Throwable): String = when (error) {
        is CancellationException -> throw error
        is ConnectorInstaller.ConfigWriteFailed -> context.getString(R.string.file_save_failed_toast)
        else -> error.message ?: error::class.java.simpleName
    }
}
