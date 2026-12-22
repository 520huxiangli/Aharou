package com.aharou.feature.settings.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.DashboardContext
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderDashboardState
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.modelMetadataKey
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.settings.domain.service.ProviderDashboardRunner
import dagger.Lazy
import dagger.hilt.android.ActivityRetainedLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ActivityRetainedScoped
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class ChatSettingsViewModel @Inject constructor(
    private val shared: ChatProviderState,
    defaults: DefaultModelSettingsRepository,
    executionModeHolder: ExecutionModeHolder,
    remoteSshConnection: RemoteSshConnection,
    private val updateSettings: UpdateCheckSettingsRepository,
    private val updates: AppUpdateController,
) : ViewModel() {
    val providers = shared.providers
    val modelMetadata = shared.modelMetadata
    val providerDashboards = shared.providerDashboards
    val enterToSend = shared.enterToSend
    val defaultModelProviderId = defaults.providerIdFlow.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val defaultModel = defaults.modelFlow.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val executionMode = executionModeHolder.mode
    val connectionState = remoteSshConnection.connectionState

    fun resolveModelMetadata(providerId: String, type: ProviderType, modelIds: List<String>) =
        shared.resolveModelMetadata(providerId, type, modelIds)
    fun loadAllModelMetadata() = shared.loadAllModelMetadata()
    fun refreshProviderDashboard(provider: AIProviderConfig, context: DashboardContext? = null, force: Boolean = false) =
        shared.refreshProviderDashboard(provider, context, force)

    val updateCheckState = updates.checkState
    val updateDownloadState = updates.downloadState
    fun currentAppVersion() = updateSettings.currentVersionName()
    fun checkUpdate(manual: Boolean) = updates.check(manual)
    fun dismissUpdateCheck() = updates.dismiss()
    fun downloadUpdate() = updates.download()
    fun cancelDownload() = updates.cancelDownload()
    fun claimUpdateSystemInstall(request: UpdateDownloadUiState.Ready) = updates.claim(request)
    fun reportUpdateSystemInstallFailed(request: UpdateDownloadUiState.Ready) = updates.installer.failed(request)
    fun onUpdateSystemInstallerReturned() = updates.installer.returned()
}

// 两个页面必须共享同一份排序、模型能力和面板失效状态，避免重复订阅并解密供应商列表。
@ActivityRetainedScoped
class ChatProviderState @Inject constructor(
    lifecycle: ActivityRetainedLifecycle,
    repository: AIProviderRepository,
    general: GeneralSettingsRepository,
    private val metadataService: Lazy<ModelMetadataService>,
    private val dashboardRunner: Lazy<ProviderDashboardRunner>,
    @param:ApplicationContext private val appContext: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _providers = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    val providers = _providers.asStateFlow()
    private val _modelMetadata = MutableStateFlow<Map<String, ModelMetadata>>(emptyMap())
    val modelMetadata = _modelMetadata.asStateFlow()
    private val _providerDashboards = MutableStateFlow<Map<String, ProviderDashboardState>>(emptyMap())
    val providerDashboards = _providerDashboards.asStateFlow()
    val enterToSend = general.enterToSendFlow.stateIn(scope, SharingStarted.Eagerly, false)

    init {
        lifecycle.addOnClearedListener { scope.cancel() }
        // 引导在设置页返回前后直接读取 providers.value，不能等聊天页恢复订阅才刷新。
        scope.launch { repository.getAllProviders().collect { _providers.value = it } }
    }

    internal fun applyProviderOrder(reordered: List<AIProviderConfig>) {
        _providers.value = reordered
    }

    internal fun resolveModelMetadata(providerId: String, type: ProviderType, modelIds: List<String>) {
        scope.launch {
            val resolved = resolve(providerId, type, modelIds)
            if (resolved.isNotEmpty()) _modelMetadata.update { it + resolved }
        }
    }

    internal fun loadAllModelMetadata() {
        val enabled = providers.value.filter { it.isEnabled }
        if (enabled.isEmpty()) return
        scope.launch {
            // 批量解析只发布一次，避免每个供应商都触发模型选择页重组。
            val resolved = mutableMapOf<String, ModelMetadata>()
            for (provider in enabled) {
                resolved.putAll(resolve(provider.id, provider.type, provider.models))
            }
            if (resolved.isNotEmpty()) _modelMetadata.update { it + resolved }
        }
    }

    private suspend fun resolve(providerId: String, type: ProviderType, models: List<String>): Map<String, ModelMetadata> {
        val ids = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return emptyMap()
        return metadataService.get().resolveAll(providerId, type, ids)
            .mapKeys { (model, _) -> modelMetadataKey(providerId, model) }
    }

    internal fun invalidateDashboard(providerId: String) {
        _providerDashboards.update { it - providerId }
    }

    internal fun refreshProviderDashboard(provider: AIProviderConfig, context: DashboardContext?, force: Boolean) {
        val id = provider.id
        if (provider.dashboardScriptPath.isBlank()) return invalidateDashboard(id)
        val current = providerDashboards.value[id]
        if (!force && current is ProviderDashboardState.Success) return
        if (current is ProviderDashboardState.Loading) return
        scope.launch {
            // 刷新已有内容时保留原高度，避免面板闪烁。
            if (current !is ProviderDashboardState.Success) {
                _providerDashboards.update { it + (id to ProviderDashboardState.Loading) }
            }
            val next = dashboardRunner.get().runScript(provider, context = context).fold(
                onSuccess = { ProviderDashboardState.Success(it) },
                onFailure = { ProviderDashboardState.Error(it.message ?: appContext.getString(R.string.dashboard_query_failed)) }
            )
            _providerDashboards.update { if (id in it) it + (id to next) else it }
        }
    }
}
