package com.aharou.feature.plugin.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.data.import.OperitImportReport
import com.aharou.feature.plugin.data.index.NoMatchingReleaseException
import com.aharou.feature.plugin.data.index.PluginIndexClient
import com.aharou.feature.plugin.data.index.PluginIndexException
import com.aharou.feature.plugin.data.index.PluginIndexPlugin
import com.aharou.feature.plugin.data.index.PluginIndexSource
import com.aharou.feature.plugin.data.index.PluginOfficialRepositories
import com.aharou.feature.plugin.data.index.PluginIndexSourceRepository
import com.aharou.feature.plugin.data.index.PluginRepoStats
import com.aharou.feature.plugin.domain.PluginError
import com.aharou.feature.plugin.domain.PluginInstallOrigin
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginPreview
import com.aharou.feature.plugin.domain.PluginPreviewResult
import com.aharou.feature.plugin.domain.SemVer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call

data class PluginStoreItem(
    val plugin: PluginIndexPlugin,
    val source: PluginIndexSource,
    val installedVersion: String?,
    val updateAvailable: Boolean,
    val compatible: Boolean,
    /** 插件源码仓库是否归属 AiCode 官方账号。 */
    val official: Boolean
)

/** 插件来源徽标：官方仓库、第三方仓库、本地或侧载（索引里没有远程仓库地址）。 */
internal enum class PluginBadgeKind { OFFICIAL, UNOFFICIAL, LOCAL }

internal fun PluginStoreItem.badgeKind(): PluginBadgeKind = when {
    official -> PluginBadgeKind.OFFICIAL
    plugin.repository.isBlank() -> PluginBadgeKind.LOCAL
    else -> PluginBadgeKind.UNOFFICIAL
}

/** 安装状态按「来源 + 插件」区分：不同索引收录同 id 插件时互不覆盖。 */
internal fun PluginStoreItem.installKey(): String = "${source.id}:${plugin.id}"

data class PluginStorePreview(
    val preview: PluginPreview,
    val origin: PluginInstallOrigin,
    val expectedRepository: String?,
    val sourceLabel: String,
    val officialSource: Boolean,
    /** 宿主内置来源（如 AiCode 商店）：仓库地址取自索引，可信但不算官方。 */
    val trustedSource: Boolean = false,
    /** Operit 包转换后的兼容性对照；普通索引安装为 null。 */
    val operitReport: OperitImportReport? = null,
    /** 触发这次预览的 Operit 市场条目 ID，用来把预览回填到对应详情页。 */
    val operitItemId: String? = null
)

enum class PluginStoreErrorCode {
    NETWORK,
    INVALID_INDEX,
    NO_COMPATIBLE_RELEASE,
    DOWNLOAD_FAILED,
    PREVIEW_FAILED
}

data class PluginStoreError(
    val code: PluginStoreErrorCode,
    val detail: String? = null,
    val pluginError: PluginError? = null,
    /** 安装/下载错误所属的插件；索引错误为 null。 */
    val pluginId: String? = null
)

data class PluginStoreUiState(
    /** 首次读取来源前就显示加载态，避免先闪一下空列表。 */
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val sources: List<PluginIndexSource> = emptyList(),
    val items: List<PluginStoreItem> = emptyList(),
    /** 每个已安装插件可用的最高版本更新条目；供已安装页展示「可更新」。 */
    val updatesByPluginId: Map<String, PluginStoreItem> = emptyMap(),
    val error: PluginStoreError? = null,
    /** 正在安装的条目键（`sourceId:pluginId`）；同一时刻只允许一个安装任务。 */
    val installingKey: String? = null,
    /** 当前安装任务的下载进度 0f..1f；没有安装任务时为 null。 */
    val downloadProgress: Float? = null,
    /** 详情页的仓库指标（星标 / 下载量），按插件 id 缓存。 */
    val repoStatsById: Map<String, PluginRepoStats> = emptyMap(),
    val preview: PluginStorePreview? = null
)

@HiltViewModel
class PluginStoreViewModel @Inject constructor(
    private val client: PluginIndexClient,
    private val sourceRepository: PluginIndexSourceRepository,
    private val manager: PluginManager
) : ViewModel() {

    private val _state = MutableStateFlow(PluginStoreUiState())
    val state: StateFlow<PluginStoreUiState> = _state.asStateFlow()

    /** 一次加载结束后要提示的失败来源数；仅在用户下拉刷新或确实有来源失败时发送。 */
    private val _refreshResult = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val refreshResult: SharedFlow<Int> = _refreshResult.asSharedFlow()

    /** 来源地址列表变化时才重新拉取；markFetched 等只改时间戳的写入不会触发加载。 */
    private var loadedUrls: List<String>? = null
    private var loadToken = 0

    /** 安装任务的句柄与网络调用：用户取消时要同时断掉下载与协程。 */
    private var installJob: Job? = null
    @Volatile private var installCall: Call? = null

    init {
        viewModelScope.launch {
            sourceRepository.sources.collect { sources ->
                _state.update { it.copy(sources = sources) }
                val urls = sources.map { it.indexUrl }
                if (urls != loadedUrls) {
                    loadedUrls = urls
                    loadAll(force = false)
                }
            }
        }
        viewModelScope.launch {
            manager.plugins.collect { installed ->
                val versions = installed.associate { it.id to it.record.version }
                _state.update { current ->
                    val updatedItems = current.items.map { item ->
                        val version = versions[item.plugin.id]
                        item.copy(
                            installedVersion = version,
                            updateAvailable = isNewer(item.plugin.version, version)
                        )
                    }
                    current.copy(
                        items = updatedItems,
                        updatesByPluginId = updatesOf(updatedItems)
                    )
                }
            }
        }
    }

    fun refresh() {
        loadAll(force = true)
    }

    /** 按来源顺序依次拉取，条目也按来源顺序叠加；单个来源失败时保留它上次的条目。 */
    private fun loadAll(force: Boolean) {
        val sources = _state.value.sources
        if (sources.isEmpty()) return
        val token = ++loadToken
        _state.update { it.copy(loading = true, refreshing = it.items.isNotEmpty(), error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val installed = manager.plugins.value.associate { it.id to it.record.version }
            val previous = _state.value.items.groupBy { it.source.id }
            val items = mutableListOf<PluginStoreItem>()
            fun storeItems(source: PluginIndexSource, plugins: List<PluginIndexPlugin>): List<PluginStoreItem> =
                plugins.map { plugin ->
                    PluginStoreItem(
                        plugin = plugin,
                        source = source,
                        installedVersion = installed[plugin.id],
                        updateAvailable = isNewer(plugin.version, installed[plugin.id]),
                        compatible = client.isCompatible(plugin),
                        official = PluginOfficialRepositories.isOfficial(plugin.repository)
                    )
                }
            // 先出缓存：命中时立刻展示上次的索引，网络慢也不用盯着空页等。
            val cachedItems = mutableListOf<PluginStoreItem>()
            sources.forEach { source ->
                runCatching { client.readCachedIndex(source) }.getOrNull()?.let { snapshot ->
                    cachedItems += storeItems(source, snapshot.index.plugins)
                }
            }
            if (cachedItems.isNotEmpty() && token == loadToken) {
                val mergedCached = mergeById(cachedItems)
                _state.update {
                    it.copy(loading = false, items = mergedCached, updatesByPluginId = updatesOf(mergedCached))
                }
            }
            var firstError: PluginStoreError? = null
            var failureCount = 0
            val fetchedResults = coroutineScope {
                sources.map { source ->
                    async { source to runCatching { client.fetchIndex(source, forceRefresh = force) } }
                }.awaitAll()
            }
            if (token != loadToken) return@launch
            fetchedResults.forEach { (source, result) ->
                result.onSuccess { snapshot ->
                    items += storeItems(source, snapshot.index.plugins)
                    if (!snapshot.stale) {
                        sourceRepository.markFetched(source.id, snapshot.fetchedAt)
                    }
                }.onFailure { e ->
                    FileLogger.w(TAG, "读取插件索引失败: ${source.id}", e)
                    failureCount++
                    if (firstError == null) {
                        firstError = PluginStoreError(
                            code = if (e is PluginIndexException) {
                                PluginStoreErrorCode.INVALID_INDEX
                            } else {
                                PluginStoreErrorCode.NETWORK
                            },
                            detail = e.message
                        )
                    }
                    items += previous[source.id].orEmpty()
                }
            }
            // 多个索引可能收录同一个插件（上游商店与自家商店有重叠）：按 id 合并，
            // 保留版本更高的一条，同版本优先官方源，避免列表里出现两个同名条目。
            val merged = mergeById(items)
            _state.update {
                it.copy(
                    loading = false,
                    refreshing = false,
                    items = merged,
                    updatesByPluginId = updatesOf(merged),
                    error = firstError
                )
            }
            if (force || failureCount > 0) {
                _refreshResult.tryEmit(failureCount)
            }
        }
    }

    private fun mergeById(items: List<PluginStoreItem>): List<PluginStoreItem> =
        items.groupBy { it.plugin.id }.values.map { candidates ->
            candidates.maxWithOrNull(
                compareBy<PluginStoreItem>(
                    { SemVer.parse(it.plugin.version.orEmpty()) ?: SemVer(0, 0, 0) },
                    { if (it.official) 1 else 0 }
                )
            ) ?: candidates.first()
        }

    /** 详情页进入时拉一次仓库指标；失败静默，不影响详情其它内容。 */
    fun loadRepoStats(item: PluginStoreItem) {
        val id = item.plugin.id
        if (_state.value.repoStatsById.containsKey(id)) return
        viewModelScope.launch {
            val stats = client.fetchRepoStats(item.plugin) ?: return@launch
            _state.update { it.copy(repoStatsById = it.repoStatsById + (id to stats)) }
        }
    }

    fun install(item: PluginStoreItem) {
        if (!item.compatible) return
        val key = item.installKey()
        if (_state.value.installingKey != null) return
        _state.update { it.copy(installingKey = key, downloadProgress = null, error = null) }
        var callRef: Call? = null
        installJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val asset = client.resolveRelease(item.plugin)
                val packageFile = client.download(
                    asset = asset,
                    onProgress = { progress ->
                        // 只回写当前这个安装任务，取消后残留的回调不能改别人的进度。
                        _state.update { state ->
                            if (state.installingKey == key) state.copy(downloadProgress = progress) else state
                        }
                    },
                    registerCall = { call ->
                        callRef = call
                        installCall = call
                    }
                )
                // 下载刚结束就被取消时不再继续预览，避免取消后又弹出安装确认。
                if (!isActive) return@launch
                val result = packageFile.file.inputStream().use { manager.preview(it) }
                when (result) {
                    is PluginPreviewResult.Ready -> {
                        val preview = result.preview
                        val manifestVersion = preview.manifest.version.toString()
                        val mismatches = buildList {
                            if (preview.manifest.id != item.plugin.id) {
                                add("id: ${preview.manifest.id} != ${item.plugin.id}")
                            }
                            if (preview.manifest.publisher != item.plugin.author) {
                                add("publisher: ${preview.manifest.publisher} != ${item.plugin.author}")
                            }
                            if (normalizeRepositoryUrl(preview.manifest.repository) !=
                                normalizeRepositoryUrl(item.plugin.repository)
                            ) {
                                add("repository: ${preview.manifest.repository} != ${item.plugin.repository}")
                            }
                            if (asset.version != manifestVersion) {
                                add("version: $manifestVersion != ${asset.version}")
                            }
                        }
                        if (mismatches.isNotEmpty()) {
                            val detail = mismatches.joinToString("; ")
                            FileLogger.w(TAG, "插件包清单与索引不一致(${item.plugin.id}): $detail")
                            manager.discard(preview.token)
                            _state.update {
                                it.copy(
                                    installingKey = null,
                                    error = PluginStoreError(
                                        code = PluginStoreErrorCode.PREVIEW_FAILED,
                                        detail = detail,
                                        pluginId = item.plugin.id
                                    )
                                )
                            }
                            return@launch
                        }
                        val official = item.official
                        _state.update {
                            it.copy(
                                installingKey = null,
                                preview = PluginStorePreview(
                                    preview = preview,
                                    origin = PluginInstallOrigin(
                                        kind = PluginInstallOrigin.KIND_INDEX,
                                        sourceId = item.source.id,
                                        sourceName = item.source.name,
                                        indexUrl = item.source.indexUrl,
                                        repository = item.plugin.repository,
                                        official = official
                                    ),
                                    expectedRepository = if (official) null else item.plugin.repository,
                                    sourceLabel = item.source.name,
                                    officialSource = official,
                                    trustedSource = item.source.builtin
                                )
                            )
                        }
                    }
                    is PluginPreviewResult.Failed -> _state.update {
                        it.copy(
                            installingKey = null,
                            error = PluginStoreError(
                                code = PluginStoreErrorCode.PREVIEW_FAILED,
                                pluginError = result.errors.firstOrNull(),
                                pluginId = item.plugin.id
                            )
                        )
                    }
                }
            } catch (e: NoMatchingReleaseException) {
                // resolveRelease 有四条失败路径，不落日志时界面只会统一显示「未找到可安装的版本」。
                FileLogger.w(TAG, "解析插件版本失败: ${item.plugin.id}", e)
                _state.update {
                    it.copy(
                        installingKey = null,
                        error = PluginStoreError(
                            code = PluginStoreErrorCode.NO_COMPATIBLE_RELEASE,
                            detail = e.message,
                            pluginId = item.plugin.id
                        )
                    )
                }
            } catch (e: CancellationException) {
                // 用户取消下载：client 已删掉半截文件，这里只让 finally 收尾，不能当成下载失败。
                throw e
            } catch (e: Exception) {
                FileLogger.w(TAG, "下载插件失败: ${item.plugin.id}", e)
                _state.update {
                    it.copy(
                        installingKey = null,
                        error = PluginStoreError(
                            code = PluginStoreErrorCode.DOWNLOAD_FAILED,
                            detail = e.message,
                            pluginId = item.plugin.id
                        )
                    )
                }
            } finally {
                if (installCall === callRef) installCall = null
                // 已经清掉键的失败/成功分支也要把进度清空；若已有新安装接管则保持不动。
                _state.update { state ->
                    if (state.installingKey == null || state.installingKey == key) {
                        state.copy(installingKey = null, downloadProgress = null)
                    } else {
                        state
                    }
                }
            }
        }
    }

    /** 取消正在进行的安装；下载中断时 client 会删掉半截文件。 */
    fun cancelInstall() {
        installCall?.cancel()
        installJob?.cancel()
        installCall = null
        installJob = null
        _state.update { it.copy(installingKey = null, downloadProgress = null) }
    }

    fun consumePreview() {
        _state.update { it.copy(preview = null) }
    }

    private fun normalizeRepositoryUrl(url: String?): String =
        url.orEmpty()
            .trim()
            .trimEnd('/')
            .removeSuffix(".git")
            .trimEnd('/')
            .lowercase()

    private fun isNewer(candidate: String?, installed: String?): Boolean {
        if (candidate == null || installed == null) return false
        val left = SemVer.parse(candidate) ?: return false
        val right = SemVer.parse(installed) ?: return false
        return left > right
    }

    /** 每个插件取一个可用的最高版本，同一插件出现在多个来源时只提示一次。 */
    private fun updatesOf(items: List<PluginStoreItem>): Map<String, PluginStoreItem> =
        items.asSequence()
            .filter { it.updateAvailable && it.compatible }
            .groupBy { it.plugin.id }
            .mapValues { (_, candidates) ->
                candidates.maxByOrNull { item ->
                    item.plugin.version?.let(SemVer::parse) ?: SemVer(0, 0, 0)
                }!!
            }

    private companion object {
        const val TAG = "PluginStoreViewModel"
    }
}
