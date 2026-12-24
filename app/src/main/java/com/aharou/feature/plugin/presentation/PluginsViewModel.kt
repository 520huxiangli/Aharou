package com.aharou.feature.plugin.presentation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.core.watch.FileChangeHub
import com.aharou.core.watch.WatchFilter
import com.aharou.feature.agent.domain.shizuku.ShizukuManager
import com.aharou.feature.agent.domain.shizuku.ShizukuState
import com.aharou.feature.agent.domain.session.AgentRunStateStore
import com.aharou.feature.plugin.data.PluginBackupPermissionRepository
import com.aharou.feature.plugin.data.PluginDevIdentity
import com.aharou.feature.plugin.data.PluginDevPackageBuilder
import com.aharou.feature.plugin.data.PluginDevSettingsRepository
import com.aharou.feature.plugin.data.PluginOverlayPermissionRepository
import com.aharou.feature.plugin.data.PluginShizukuPermissionRepository
import com.aharou.feature.plugin.data.PluginStoreSettingsRepository
import com.aharou.feature.plugin.data.import.OperitImportOutcome
import com.aharou.feature.plugin.data.import.OperitImportReport
import com.aharou.feature.plugin.data.import.OperitPluginImporter
import com.aharou.feature.plugin.data.index.PluginIndexSourceRepository
import com.aharou.feature.plugin.domain.PluginManifestParser
import com.aharou.feature.plugin.domain.ManifestParseResult
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.LocalizedText
import com.aharou.feature.plugin.domain.PluginError
import com.aharou.feature.plugin.domain.PluginErrorCode
import com.aharou.feature.plugin.domain.PluginInstallOrigin
import com.aharou.feature.plugin.domain.PluginInstallResult
import com.aharou.core.identity.UserIdentityStore
import com.aharou.feature.plugin.domain.PluginLifecycleCoordinator
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginPublisher
import com.aharou.feature.plugin.domain.PluginStatus
import com.aharou.feature.plugin.domain.PluginPreview
import com.aharou.feature.plugin.domain.PluginPreviewResult
import com.aharou.feature.plugin.domain.PluginPage
import com.aharou.feature.plugin.domain.PluginUiEntry
import com.aharou.feature.plugin.overlay.PluginOverlayManager
import com.aharou.feature.plugin.runtime.PluginDependencyResult
import com.aharou.feature.plugin.runtime.PluginEventBus
import com.aharou.feature.plugin.runtime.PluginHookDispatcher
import com.aharou.feature.plugin.runtime.PluginHostApiDispatcher
import com.aharou.feature.plugin.runtime.PluginModelService
import com.aharou.feature.plugin.runtime.PluginRuntimeManager
import com.aharou.feature.plugin.runtime.PluginRuntimeProcessStatus
import com.aharou.feature.plugin.runtime.PluginRuntimeStatus
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** 导入插件包的界面状态。 */
sealed interface PluginImportState {
    data object Idle : PluginImportState

    data object Reading : PluginImportState

    /**
     * 包已通过校验，等待使用者确认。
     */
    data class Preview(
        val preview: PluginPreview,
        val installing: Boolean = false,
        val error: PluginError? = null,
        /** 开发者侧载来源目录名；普通 zip 导入为 null。 */
        val sourceDirName: String? = null,
        val sourceModified: Long? = null,
        /** 在线安装的来源；本地导入保持默认 local。 */
        val origin: PluginInstallOrigin = PluginInstallOrigin(),
        /** 非官方在线安装需要使用者手动输入该插件的源码仓库地址。 */
        val expectedRepository: String? = null,
        /** 展示用来源名称，例如「AiCode Plugins」。 */
        val sourceLabel: String? = null,
        /** 来源是否在宿主官方白名单内；只有它为 true 时跳过手输仓库。 */
        val officialSource: Boolean = false,
        /** 宿主内置来源（如 AiCode 商店）：仓库地址取自索引，可信但不算官方。 */
        val trustedSource: Boolean = false,

        /** Operit 包的能力对照；普通插件包导入为 null。 */
        val operitReport: OperitImportReport? = null
    ) : PluginImportState

    data class Failed(val errors: List<PluginError>) : PluginImportState
}

/** 依赖准备的界面状态；按插件 ID 隔离。 */
data class PluginDependencyUiState(
    val running: Boolean = false,
    val ready: Boolean? = null,
    val message: String? = null
)

/** 开发者目录里的一个插件项目；安装/重载按目录重新打包。 */
data class PluginDevProject(
    val dirName: String,
    val pluginId: String,
    val version: String,
    val installedVersion: String?,
    val lastModified: Long,
    val error: String? = null,
    val name: LocalizedText? = null,
    val description: LocalizedText? = null,
    val publisher: String? = null,
    val sourceId: String = ""
) {
    internal val identity = sourceId.takeIf { it.isNotEmpty() }?.let { PluginDevIdentity(it, dirName) }

    internal fun installed(plugins: List<InstalledPlugin>): InstalledPlugin? =
        plugins.firstOrNull { identity?.owns(it.record) == true }
}

/**
 * 同 ID 替换时来源是否变化：索引来源、源码仓库或官方标记任一不同，
 * 以及本地导入与在线来源互换，都算换了来源。
 */
internal fun installSourceChanged(preview: PluginPreview, origin: PluginInstallOrigin): Boolean {
    if (preview.installedVersion == null) return false
    val installedFromIndex = preview.installedSourceId != null
    val installFromIndex = origin.kind == PluginInstallOrigin.KIND_INDEX
    return installedFromIndex != installFromIndex ||
        preview.installedSourceId != origin.sourceId ||
        preview.installedRepository != origin.repository ||
        (preview.installedOfficial ?: false) != origin.official
}

@HiltViewModel
class PluginsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val manager: PluginManager,
    private val fileAccess: FileAccessProvider,
    private val pathHomeResolver: PathHomeResolver,
    private val fileChangeHub: FileChangeHub,
    private val eventBus: PluginEventBus,
    private val pluginRuntimeManager: PluginRuntimeManager,
    private val pluginHookDispatcher: PluginHookDispatcher,
    private val lifecycleCoordinator: PluginLifecycleCoordinator,
    private val shizukuPermissionRepository: PluginShizukuPermissionRepository,
    private val overlayPermissionRepository: PluginOverlayPermissionRepository,
    private val backupPermissionRepository: PluginBackupPermissionRepository,
    private val overlayManager: PluginOverlayManager,
    private val shizukuManager: ShizukuManager,
    private val devSettingsRepository: PluginDevSettingsRepository,
    private val indexSourceRepository: PluginIndexSourceRepository,
    private val storeSettingsRepository: PluginStoreSettingsRepository,
    private val pageEnvironment: PluginPageEnvironment,
    private val modelService: PluginModelService,
    private val agentRunStateStore: AgentRunStateStore,
    private val pluginPublisher: PluginPublisher,
    private val hostApiDispatcher: PluginHostApiDispatcher
) : ViewModel() {

    val plugins: StateFlow<List<InstalledPlugin>> = manager.plugins
    private val devToggleTargets = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val toggleTargets: StateFlow<Map<String, Boolean>> = combine(lifecycleCoordinator.toggleTargets, devToggleTargets) { active, dev ->
        active + dev
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** 上传插件到官方索引的结果文案；null 表示没有进行中的上传，空串表示进行中。 */
    private val _publishState = MutableStateFlow<String?>(null)
    val publishState: StateFlow<String?> = _publishState.asStateFlow()

    /** 没权限直推时导出的提交包；非空时 UI 给出分享入口。 */
    private val _publishExport = MutableStateFlow<java.io.File?>(null)
    val publishExport: StateFlow<java.io.File?> = _publishExport.asStateFlow()

    fun publish(id: String) {
        if (_publishState.value != null) return
        _publishState.value = ""
        viewModelScope.launch(Dispatchers.IO) {
            val displayName = runCatching { UserIdentityStore.observe(context).first().name }.getOrDefault("")
            val result = pluginPublisher.publish(id, displayName)
            _publishExport.value = result.submissionZip
            _publishState.value = result.message
        }
    }

    /** 插件包目录：面板 WebView 从这里取包内资源。 */
    fun pluginInstallDir(pluginId: String): java.io.File = manager.installDirFor(pluginId)

    fun clearPublishState() {
        _publishState.value = null
        _publishExport.value = null
    }

    val loaded: StateFlow<Boolean> = manager.isLoaded

    val shizukuState: StateFlow<ShizukuState> = shizukuManager.state

    /** 已授权的插件；停用/卸载后自动从集合中消失。 */
    val shizukuGrantedPluginIds: StateFlow<Set<String>> =
        combine(manager.plugins, shizukuPermissionRepository.grants) { plugins, grants ->
            plugins.filter { plugin ->
                plugin.isActive && plugin.content.shizuku != null && grants.containsKey(plugin.id)
            }.map { it.id }.toSet()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** 已开启悬浮窗授权的插件；停用、卸载或撤销后自动从集合中消失。 */
    val overlayGrantedPluginIds: StateFlow<Set<String>> =
        combine(manager.plugins, overlayPermissionRepository.grants) { plugins, grants ->
            plugins.filter { plugin ->
                plugin.isActive && plugin.content.overlay != null && grants.containsKey(plugin.id)
            }.map { it.id }.toSet()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** 已授权接收备份 / 还原事件的插件；停用、卸载或撤销后自动从集合中消失。 */
    val backupGrantedPluginIds: StateFlow<Set<String>> =
        combine(manager.plugins, backupPermissionRepository.grants) { plugins, grants ->
            plugins.filter { plugin ->
                plugin.isActive && plugin.content.backup != null && grants.containsKey(plugin.id)
            }.map { it.id }.toSet()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _importState = MutableStateFlow<PluginImportState>(PluginImportState.Idle)
    val importState: StateFlow<PluginImportState> = _importState.asStateFlow()

    private val _dependencyStates = MutableStateFlow<Map<String, PluginDependencyUiState>>(emptyMap())
    val dependencyStates: StateFlow<Map<String, PluginDependencyUiState>> = _dependencyStates.asStateFlow()

    private val _devMode = MutableStateFlow(false)
    val devMode: StateFlow<Boolean> = _devMode.asStateFlow()

    /** 插件设置里的索引仓库输入框内容，一行一个地址。 */
    private val _indexSourceText = MutableStateFlow("")
    val indexSourceText: StateFlow<String> = _indexSourceText.asStateFlow()

    /** 插件设置里的镜像加速地址；只作用于 GitHub 托管的索引与插件包。 */
    private val _downloadMirror = MutableStateFlow("")
    val downloadMirror: StateFlow<String> = _downloadMirror.asStateFlow()

    private var indexSourceSaveJob: Job? = null
    private var downloadMirrorSaveJob: Job? = null

    /** 开发者目录固定挂在容器 `~/.aharou/plugin-dev`，每个子目录是一个插件项目。 */
    val devRootPath: String = "~/.aharou/plugin-dev"

    private val _devProjects = MutableStateFlow<List<PluginDevProject>>(emptyList())
    val devProjects: StateFlow<List<PluginDevProject>> = _devProjects.asStateFlow()

    private val _devRefreshing = MutableStateFlow(false)
    val devRefreshing: StateFlow<Boolean> = _devRefreshing.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** 各插件运行时进程的只读状态；直接转运行时管理的流，进程起停与失败都会推上来。 */
    val runtimeProcessStatuses: StateFlow<Map<String, PluginRuntimeProcessStatus>> =
        pluginRuntimeManager.processStatuses

    /** 插件运行时容器的环境状态；null 表示尚未检测完成。 */
    private val _runtimeContainerStatus = MutableStateFlow<PluginRuntimeStatus?>(null)
    val runtimeContainerStatus: StateFlow<PluginRuntimeStatus?> = _runtimeContainerStatus.asStateFlow()
    private var runtimeStatusJob: Job? = null

    private var devWatcherJob: Job? = null
    private val devLastLoaded = ConcurrentHashMap<String, Long>()
    private val devScanMutex = Mutex()

    init {
        viewModelScope.launch(Dispatchers.IO) { manager.ensureLoaded() }
        viewModelScope.launch {
            devSettingsRepository.enabled.collect { enabled ->
                _devMode.value = enabled
                if (enabled) {
                    refreshDevProjects()
                    startDevWatcher()
                } else {
                    devWatcherJob?.cancel()
                    devWatcherJob = null
                    _devProjects.value = emptyList()
                }
            }
        }
        viewModelScope.launch {
            val urls = indexSourceRepository.customIndexUrls.first()
            if (_indexSourceText.value.isEmpty()) _indexSourceText.value = urls.joinToString("\n")
        }
        viewModelScope.launch {
            if (_downloadMirror.value.isEmpty()) {
                _downloadMirror.value = storeSettingsRepository.downloadMirror.first()
            }
        }
        refreshRuntimeStatus()
    }

    fun import(uri: Uri) {
        if (_importState.value !is PluginImportState.Idle && _importState.value !is PluginImportState.Failed) return
        _importState.value = PluginImportState.Reading
        viewModelScope.launch(Dispatchers.IO) {
            val payload = readImportPayload(uri)
            if (payload is ImportPayload.Failed) {
                _importState.value = PluginImportState.Failed(listOf(payload.error))
                return@launch
            }
            val bytes = (payload as ImportPayload.Ok).bytes
            var operitReport: OperitImportReport? = null
            // Operit 包先转成宿主自己的插件包再走同一条预览/安装流程；其余包原样交给现有读取逻辑
            val result = when (val outcome = OperitPluginImporter.prepare(payload.fileName, bytes)) {
                is OperitImportOutcome.NotOperit -> manager.preview(ByteArrayInputStream(bytes))
                is OperitImportOutcome.Rejected -> PluginPreviewResult.Failed(outcome.errors)
                is OperitImportOutcome.Importable -> {
                    operitReport = outcome.report
                    manager.preview(ByteArrayInputStream(outcome.zip))
                }
            }
            _importState.value = when (result) {
                is PluginPreviewResult.Ready -> PluginImportState.Preview(
                    preview = result.preview,
                    operitReport = operitReport
                )
                is PluginPreviewResult.Failed -> PluginImportState.Failed(result.errors)
            }
        }
    }

    /** 先把整包读进内存：要按包内结构判断形态，交回读取器时就无法再回头读这个流。 */
    private fun readImportPayload(uri: Uri): ImportPayload {
        return try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return ImportPayload.Failed(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE))
            input.use { stream ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    if (buffer.size() + read > MAX_IMPORT_BYTES) {
                        return ImportPayload.Failed(PluginError(PluginErrorCode.ARCHIVE_TOO_LARGE))
                    }
                    buffer.write(chunk, 0, read)
                }
                if (buffer.size() == 0) {
                    return ImportPayload.Failed(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE, "empty"))
                }
                ImportPayload.Ok(buffer.toByteArray(), queryDisplayName(uri))
            }
        } catch (e: IOException) {
            FileLogger.w(TAG, "打开插件包失败", e)
            ImportPayload.Failed(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE))
        } catch (e: SecurityException) {
            FileLogger.w(TAG, "没有读取插件包的权限", e)
            ImportPayload.Failed(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE))
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private sealed interface ImportPayload {
        class Ok(val bytes: ByteArray, val fileName: String?) : ImportPayload
        class Failed(val error: PluginError) : ImportPayload
    }

    fun confirmInstall() {
        val state = _importState.value as? PluginImportState.Preview ?: return
        if (state.installing) return
        _importState.value = state.copy(installing = true, error = null)
        viewModelScope.launch(Dispatchers.IO) {
            when (val result = manager.install(state.preview.token, state.origin)) {
                is PluginInstallResult.Installed -> {
                    if (installSourceChanged(state.preview, state.origin)) {
                        // 来源变了就不沿用旧包拿到的高危授权，启用状态保持原样
                        shizukuPermissionRepository.revoke(result.pluginId)
                        overlayManager.revokePermissionAndClosePlugin(result.pluginId)
                    }
                    lifecycleCoordinator.syncProviders(result.pluginId)
                    pluginHookDispatcher.dispatchPluginInstalled(
                        result.pluginId,
                        state.preview.installedVersion
                    )
                    state.sourceDirName?.let { dirName ->
                        devLastLoaded[result.pluginId] = state.sourceModified ?: devDirModified(dirName)
                    }
                    _importState.value = PluginImportState.Idle
                    if (state.sourceDirName != null && _devMode.value) scanDevChanges()
                }
                is PluginInstallResult.Failed -> _importState.update { current ->
                    (current as? PluginImportState.Preview)?.copy(installing = false, error = result.error) ?: current
                }
            }
        }
    }

    /** 在线商店已完成下载与包校验后，把暂存包交给统一预览/安装弹层。 */
    fun showPreview(storePreview: PluginStorePreview) {
        showPreview(
            preview = storePreview.preview,
            origin = storePreview.origin,
            expectedRepository = storePreview.expectedRepository,
            sourceLabel = storePreview.sourceLabel,
            officialSource = storePreview.officialSource,
            trustedSource = storePreview.trustedSource,
            operitReport = storePreview.operitReport
        )
    }

    fun showPreview(
        preview: PluginPreview,
        origin: PluginInstallOrigin,
        expectedRepository: String?,
        sourceLabel: String?,
        officialSource: Boolean,
        trustedSource: Boolean = false,
        operitReport: OperitImportReport? = null
    ) {
        val current = _importState.value
        if (current !is PluginImportState.Idle && current !is PluginImportState.Failed) {
            if ((current as? PluginImportState.Preview)?.preview?.token != preview.token) {
                viewModelScope.launch { manager.discard(preview.token) }
            }
            return
        }
        _importState.value = PluginImportState.Preview(
            preview = preview,
            origin = origin,
            expectedRepository = expectedRepository,
            sourceLabel = sourceLabel,
            officialSource = officialSource,
            trustedSource = trustedSource,
            operitReport = operitReport
        )
    }

    /** 关闭预览 / 错误提示；预览中的暂存包同时丢弃。 */
    fun dismissImport() {
        val state = _importState.value
        if (state is PluginImportState.Reading || (state is PluginImportState.Preview && state.installing)) return
        _importState.value = PluginImportState.Idle
        if (state is PluginImportState.Preview) {
            viewModelScope.launch(Dispatchers.IO) {
                manager.discard(state.preview.token)
                if (state.sourceDirName != null && _devMode.value) scanDevChanges()
            }
        }
    }

    fun setDevMode(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { devSettingsRepository.setEnabled(enabled) }
    }

    /** 索引仓库按输入行保存；停顿后再落盘，避免每个按键都写一次 DataStore。 */
    fun setIndexSourceText(text: String) {
        _indexSourceText.value = text
        indexSourceSaveJob?.cancel()
        indexSourceSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(SETTINGS_SAVE_DEBOUNCE_MS)
            indexSourceRepository.setCustomSources(text.lines())
        }
    }

    fun setDownloadMirror(text: String) {
        _downloadMirror.value = text
        downloadMirrorSaveJob?.cancel()
        downloadMirrorSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(SETTINGS_SAVE_DEBOUNCE_MS)
            storeSettingsRepository.setDownloadMirror(text)
        }
    }

    /** 关闭插件设置弹层时立即落盘，避免刚改完就切走而丢掉暂停写入。 */
    fun savePluginSettings() {
        indexSourceSaveJob?.cancel()
        downloadMirrorSaveJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            indexSourceRepository.setCustomSources(_indexSourceText.value.lines())
            storeSettingsRepository.setDownloadMirror(_downloadMirror.value)
        }
    }

    /** 重新检测插件运行时容器的环境状态；进入详情页、回到前台或点状态时调用。 */
    fun refreshRuntimeStatus() {
        runtimeStatusJob?.cancel()
        runtimeStatusJob = viewModelScope.launch(Dispatchers.IO) {
            runCatching { pluginRuntimeManager.runtimeStatus() }
                .onSuccess { _runtimeContainerStatus.value = it }
                .onFailure { FileLogger.w(TAG, "读取插件运行时状态失败", it) }
        }
    }

    /**
     * 重启插件运行时：复用已有的 closePlugin 关掉进程，下一次工具/hook 调用会按需重新拉起，
     * 不另造一套启动流程。
     */
    fun restartRuntime(pluginId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            pluginRuntimeManager.closePlugin(pluginId)
        }
    }

    /** 重新扫描已安装插件；不重启运行中的插件进程。 */
    fun refresh() {
        if (_refreshing.value) return
        _refreshing.value = true
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { manager.refresh() }
                .onFailure { FileLogger.w(TAG, "刷新插件失败", it) }
            _refreshing.value = false
        }
    }

    fun refreshDevProjects() {
        viewModelScope.launch(Dispatchers.IO) {
            _devRefreshing.value = true
            try {
                devScanMutex.withLock {
                    val projects = scanDevProjects()
                    if (_devMode.value) _devProjects.value = projects
                }
            } finally {
                _devRefreshing.value = false
            }
        }
    }

    /** 从开发目录打 zip 后走现有预览流程，安装仍需使用者在预览里确认。 */
    fun installDevProject(project: PluginDevProject) {
        val identity = project.identity ?: return
        if (!_devMode.value || project.error != null || identity.id in toggleTargets.value) return
        if (_importState.value !is PluginImportState.Idle && _importState.value !is PluginImportState.Failed) return
        _importState.value = PluginImportState.Reading
        devToggleTargets.update { it + (identity.id to true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val modified = devDirModified(project.dirName)
                _importState.value = when (val result = previewDevProject(identity, autoReload = false)) {
                    is PluginPreviewResult.Ready -> PluginImportState.Preview(
                        preview = result.preview,
                        sourceDirName = project.dirName,
                        sourceModified = modified,
                        origin = identity.origin
                    )
                    is PluginPreviewResult.Failed -> PluginImportState.Failed(result.errors)
                }
            } finally {
                devToggleTargets.update { it - identity.id }
            }
        }
    }

    private suspend fun previewDevProject(identity: PluginDevIdentity, autoReload: Boolean): PluginPreviewResult = try {
        val zip = File.createTempFile("plugin-dev-", ".zip", context.cacheDir)
        try {
            PluginDevPackageBuilder.zipDev(File(manager.devDir, identity.dirName), zip, identity)
            zip.inputStream().use { manager.previewDev(it, identity, autoReload) }
        } finally {
            zip.delete()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.w(TAG, "打包开发插件失败: ${identity.dirName}", e)
        PluginPreviewResult.Failed(listOf(PluginError(PluginErrorCode.ARCHIVE_UNREADABLE)))
    }

    fun setDevEnabled(project: PluginDevProject, enabled: Boolean) {
        if (!_devMode.value || project.error != null) return
        val installed = project.installed(plugins.value)
        if (installed != null) setEnabled(installed, enabled)
        else if (enabled) installDevProject(project)
    }

    fun setEnabled(plugin: InstalledPlugin, enabled: Boolean) {
        if (plugin.status != PluginStatus.OK) return
        viewModelScope.launch {
            val result = try {
                lifecycleCoordinator.setEnabled(plugin.id, enabled, plugin)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "切换插件失败: ${plugin.id}", e)
                false
            }
            if (result == false) {
                android.widget.Toast.makeText(context, R.string.plugins_error_storage_failed, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun uninstall(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            lifecycleCoordinator.uninstall(id)
        }
    }

    /** 插件级 Shizuku 授权；关闭后该插件无法再通过 Shizuku 执行命令。 */
    fun setShizukuGranted(plugin: InstalledPlugin, granted: Boolean) {
        if (plugin.content.shizuku == null) return
        viewModelScope.launch(Dispatchers.IO) {
            if (granted) {
                shizukuPermissionRepository.grant(plugin.id)
            } else {
                shizukuPermissionRepository.revoke(plugin.id)
            }
        }
    }

    /** 插件级悬浮窗授权；撤销时立即关闭该插件已经打开的窗口。 */
    fun setOverlayGranted(plugin: InstalledPlugin, granted: Boolean) {
        if (plugin.content.overlay == null) return
        viewModelScope.launch(Dispatchers.IO) {
            if (granted) {
                overlayPermissionRepository.grant(plugin.id)
            } else {
                overlayManager.revokePermissionAndClosePlugin(plugin.id)
            }
        }
    }

    /** 插件级备份事件授权；撤销后宿主不再向该插件下发备份与还原文件。 */
    fun setBackupGranted(plugin: InstalledPlugin, granted: Boolean) {
        if (plugin.content.backup == null) return
        viewModelScope.launch(Dispatchers.IO) {
            if (granted) {
                backupPermissionRepository.grant(plugin.id)
            } else {
                backupPermissionRepository.revoke(plugin.id)
            }
        }
    }

    /** 扫描开发目录：每个含 plugin.json 的子目录视为一个项目。 */
    private fun scanDevProjects(): List<PluginDevProject> {
        manager.ensureLoaded()
        val installed = manager.plugins.value.associateBy { it.id }
        return manager.devDir.listFiles().orEmpty()
            .filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            .map { dir ->
                val manifestFile = File(dir, "plugin.json")
                val parsed = runCatching {
                    if (manifestFile.isFile && !Files.isSymbolicLink(manifestFile.toPath()) &&
                        manifestFile.length() <= PluginManifestParser.MAX_MANIFEST_BYTES
                    ) PluginManifestParser.parse(manifestFile.readText()) else null
                }.getOrNull()
                val lastModified = devDirModified(dir.name)
                when (parsed) {
                    is ManifestParseResult.Success -> {
                        val identity = PluginDevIdentity(parsed.manifest.id, dir.name)
                        val record = installed[identity.id]?.record
                        val conflict = record != null && !identity.owns(record)
                        PluginDevProject(
                            dirName = dir.name,
                            pluginId = identity.id,
                            sourceId = identity.sourceId,
                            version = parsed.manifest.version.toString(),
                            installedVersion = record?.version?.takeUnless { conflict },
                            lastModified = lastModified,
                            error = if (conflict) "duplicate" else null,
                            name = parsed.manifest.name,
                            description = parsed.manifest.description,
                            publisher = parsed.manifest.publisher
                        )
                    }
                    else -> PluginDevProject(
                        dirName = dir.name,
                        pluginId = "",
                        version = "",
                        installedVersion = null,
                        lastModified = lastModified,
                        error = "manifest"
                    )
                }
            }
            .sortedBy { it.dirName }
    }

    /** 开发模式开启期间监听开发目录；事件批次合并后重扫，已安装项目变化时自动重新打包替换。 */
    @OptIn(FlowPreview::class)
    private fun startDevWatcher() {
        if (devWatcherJob?.isActive == true) return
        devWatcherJob = viewModelScope.launch(Dispatchers.IO) {
            scanDevChanges()
            fileChangeHub.watchHostDir(
                hostDir = manager.devDir,
                recursive = true,
                filter = WatchFilter(ignoredNames = DEV_IGNORED_NAMES, followGitignore = false),
                fallbackPoll = false
            )
                .debounce(DEV_RELOAD_DEBOUNCE_MS)
                .collect { scanDevChanges() }
        }
    }

    /** 重扫开发目录；已安装项目内容或版本有变化时重新打包替换。 */
    private suspend fun scanDevChanges() = devScanMutex.withLock {
        val projects = scanDevProjects()
        if (!_devMode.value) return@withLock
        _devProjects.value = projects
        projects.forEach { project ->
            if (project.error != null) return@forEach
            val baseline = devLastLoaded[project.pluginId]
            val versionChanged = project.installedVersion != null &&
                project.installedVersion != project.version
            if (baseline == null && !versionChanged) {
                if (project.installedVersion != null) devLastLoaded[project.pluginId] = project.lastModified
                return@forEach
            }
            if (project.installedVersion != null &&
                (versionChanged || project.lastModified > (baseline ?: 0L))
            ) {
                if (reloadDevProject(project)) {
                    devLastLoaded[project.pluginId] = project.lastModified
                    FileLogger.i(TAG, "开发插件已重载: ${project.dirName}")
                }
            }
        }
    }

    private suspend fun reloadDevProject(project: PluginDevProject): Boolean {
        val identity = project.identity ?: return false
        val preview = previewDevProject(identity, autoReload = true) as? PluginPreviewResult.Ready ?: return false
        return try {
            if (!_devMode.value) return false
            when (val result = manager.install(preview.preview.token, identity.origin)) {
                is PluginInstallResult.Installed -> {
                    lifecycleCoordinator.syncProviders(result.pluginId)
                    pluginHookDispatcher.dispatchPluginInstalled(
                        result.pluginId,
                        preview.preview.installedVersion
                    )
                    true
                }
                is PluginInstallResult.Failed -> false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "自动重载开发插件失败: ${project.dirName}", e)
            false
        } finally {
            withContext(NonCancellable) { manager.discard(preview.preview.token) }
        }
    }

    private fun devDirModified(dirName: String): Long =
        File(manager.devDir, dirName).walkTopDown()
            .onEnter { it.name !in DEV_IGNORED_NAMES && !Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .maxOfOrNull { it.lastModified() } ?: 0L

    /** 准备依赖：在本地容器、插件安装目录执行；同一插件不并发启动两次。 */
    fun prepareDependencies(id: String) {
        if (_dependencyStates.value[id]?.running == true) return
        _dependencyStates.update { it + (id to PluginDependencyUiState(running = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            val state = when (val result = manager.prepareDependencies(id)) {
                is PluginDependencyResult.Ready -> PluginDependencyUiState(ready = true)
                is PluginDependencyResult.MissingRuntime ->
                    PluginDependencyUiState(ready = false, message = result.message)
                is PluginDependencyResult.Failed -> PluginDependencyUiState(
                    ready = false,
                    message = if (result.code == "STATE_NOT_SAVED") {
                        context.getString(R.string.plugins_dependencies_state_not_saved)
                    } else result.message
                )
            }
            _dependencyStates.update { it + (id to state) }
        }
    }

    /** 插件专属数据目录；槽位入口与桥必须使用同一落点。 */
    fun dataDirFor(pluginId: String): File = manager.dataDirFor(pluginId)

    /**
     * 槽位动作入口：复核插件仍启用后调用 runtime 的 `ui.invoke`。
     * handler 返回 `{message}` 时交给 UI 显示；失败返回错误文案。
     */
    fun runUiAction(
        entry: PluginUiEntry,
        entryContext: PluginEntryContext,
        onMessage: (String?) -> Unit
    ) {
        val handler = entry.handler ?: return
        viewModelScope.launch {
            val message = try {
                val plugin = manager.plugins.value.firstOrNull { it.id == entry.pluginId && it.isActive }
                    ?: throw IllegalStateException(context.getString(R.string.plugin_tool_not_authorized))
                val runtime = plugin.content.runtime
                    ?: throw IllegalStateException(context.getString(R.string.plugin_runtime_failed))
                val result = withContext(Dispatchers.IO) {
                    pluginRuntimeManager.invoke(
                        pluginId = plugin.id,
                        version = plugin.record.version,
                        runtime = runtime,
                        handler = handler,
                        args = buildJsonObject {
                            put("entryId", entry.localId)
                            put("slot", entry.slot)
                            entryContext.sessionId?.let { put("sessionId", it) }
                            entryContext.path?.let { put("path", it) }
                            entryContext.isDirectory?.let { put("isDirectory", it) }
                            entryContext.selection?.let { put("selection", it) }
                            entryContext.language?.let { put("language", it) }
                            entryContext.lineStart?.let { put("lineStart", it) }
                            entryContext.lineEnd?.let { put("lineEnd", it) }
                        },
                        method = "ui.invoke",
                        timeoutMs = ACTION_TIMEOUT_MS
                    )
                }
                (result as? JsonObject)?.get("message")?.let { (it as? JsonPrimitive)?.contentOrNull }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "插件槽位动作失败: ${entry.pluginId}/${entry.localId}", e)
                e.message ?: context.getString(R.string.plugin_runtime_failed)
            }
            onMessage(message)
        }
    }

    /** Compose DSL 面板的桥：与页面桥共用同一个运行时调用面，不需要 WebView。 */
    internal fun createDslBridge(pluginId: String): PluginDslBridge =
        PluginDslBridge(
            pluginId = pluginId,
            pluginManager = manager,
            pluginRuntimeManager = pluginRuntimeManager
        )

    /** 为插件设置页构造宿主桥；桥与 WebView 一起缓存，由 [PluginWebViewCache] 统一释放。 */
    fun createWebBridge(
        page: PluginPage,
        pluginVersion: String,
        languageTag: String,
        theme: () -> String,
        onClosePage: () -> Unit,
        post: (String) -> Unit,
        pageContext: () -> PluginEntryContext = { PluginEntryContext() }
    ): PluginWebBridge {
        return PluginWebBridge(
            context = context,
            page = page,
            pluginVersion = pluginVersion,
            languageTag = languageTag,
            fileAccess = fileAccess,
            homeResolver = pathHomeResolver,
            eventBus = eventBus,
            pluginManager = manager,
            pluginRuntimeManager = pluginRuntimeManager,
            modelService = modelService,
            agentRunStateStore = agentRunStateStore,
            hostApiDispatcher = hostApiDispatcher,
            environment = pageEnvironment,
            theme = theme,
            onClosePage = onClosePage,
            post = post,
            pageContext = pageContext
        )
    }

    private companion object {
        const val TAG = "PluginsViewModel"

        /** 插件包与 Operit 包共用的内存读取上限；超出就报「压缩包过大」，不再继续读。
         *  必须不小于安装器限额（PluginPackageReader.Limits.maxArchiveBytes）。 */
        const val MAX_IMPORT_BYTES = 64 * 1024 * 1024
        const val DEV_RELOAD_DEBOUNCE_MS = 500L
        const val SETTINGS_SAVE_DEBOUNCE_MS = 500L
        const val ACTION_TIMEOUT_MS = 10_000L

        /** 构建产物类目录不参与开发目录监听，避免一次编译触发整批重扫。 */
        val DEV_IGNORED_NAMES = setOf(".git", "node_modules", ".venv", "__pycache__", ".idea")
    }
}
