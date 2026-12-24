package com.aharou.feature.settings.presentation

import android.content.Context
import android.net.Uri
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerImageCatalog
import com.aharou.feature.agent.domain.container.ContainerImageEntry
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.RootfsSource
import com.aharou.feature.agent.domain.container.sha256For
import com.aharou.feature.settings.data.remote.ContainerImageDownloader
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.settings.data.repository.DownloadedImageRecord
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 容器镜像的目录、下载与已下载记录。
 *
 * 从 `SettingsViewModel` 整块搬出：这一块自己带一串 Room / DataStore 订阅、下载 Job 和
 * 六个界面状态，与设置页其余开关没有耦合。搬走后主 ViewModel 不再持有镜像相关符号。
 *
 * 生命周期：单例常驻，[ensureStarted] 后才开始收集（设置页首次建 ViewModel 时调用）。
 */
@Singleton
class ContainerImageController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val catalog: ContainerImageCatalog,
    private val containerSettings: ContainerSettingsRepository,
    private val downloader: ContainerImageDownloader,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var started = false

    private val _imageCatalog = MutableStateFlow<List<ContainerImageEntry>>(emptyList())
    val imageCatalog: StateFlow<List<ContainerImageEntry>> = _imageCatalog.asStateFlow()

    /** 全局下载源 id 列表（来自目录 JSON 的 sources 键，保持顺序），供右上角切换。 */
    private val _sourceOptions = MutableStateFlow<List<String>>(emptyList())
    val sourceOptions: StateFlow<List<String>> = _sourceOptions.asStateFlow()

    /** 当前选中的下载源（默认 Aharou 自建源；清单里没有该源时自动兜底到其他可用源）。 */
    private val _selectedSource = MutableStateFlow("aharou")
    val selectedSource: StateFlow<String> = _selectedSource.asStateFlow()

    /** 已下载/已安装的镜像记录（entryId → 记录），跨重启保留。 */
    private val _downloaded = MutableStateFlow<Map<String, DownloadedImageRecord>>(emptyMap())
    val downloaded: StateFlow<Map<String, DownloadedImageRecord>> = _downloaded.asStateFlow()

    /** 当前选中源下无下载 URL 的镜像 id（如腾讯云不提供 Ubuntu），UI 据此禁用下载按钮。 */
    private val _unavailableIds = MutableStateFlow<Set<String>>(emptySet())
    val unavailableIds: StateFlow<Set<String>> = _unavailableIds.asStateFlow()

    private val _download = MutableStateFlow<ContainerImageDownloadUiState>(ContainerImageDownloadUiState.Idle)
    val download: StateFlow<ContainerImageDownloadUiState> = _download.asStateFlow()

    /** 当前下载实时速率（字节/秒），随 150ms 节流回调刷新，空闲/结束时归零。 */
    private val _downloadSpeedBytesPerSec = MutableStateFlow(0L)
    val downloadSpeedBytesPerSec: StateFlow<Long> = _downloadSpeedBytesPerSec.asStateFlow()

    /**
     * 删除被拒时的占用方容器名（null = 没有提示）。
     * 镜像一旦被导入为容器，rootfs 就是那个容器的根目录，删了文件容器就永久报「布局缺失」。
     */
    private val _deleteBlocked = MutableStateFlow<String?>(null)
    val deleteBlocked: StateFlow<String?> = _deleteBlocked.asStateFlow()

    /** 当前下载任务句柄，取消下载时 cancel 它（底层 OkHttp call 同步中断）。 */
    private var downloadJob: Job? = null

    // UI 状态只表示最后一次操作，取消收尾和新下载可能重叠。登记从创建临时文件前持续到记录落盘后。
    private val sweepLock = Mutex()
    private val activeDownloads = mutableSetOf<String>()

    fun ensureStarted() {
        if (started) return
        started = true
        // 避免冷启动在主线程读盘并解析 JSON：统一切到 Dispatchers.IO 加载目录与源列表。
        scope.launch(Dispatchers.IO) {
            catalog.load()
        }
        // 订阅目录完整快照（sources + images）：冷启动异步 load() 与远端刷新完成后同步更新列表与下载源。
        scope.launch {
            catalog.catalogData.collect { data ->
                if (data.images.isNotEmpty()) _imageCatalog.value = data.images
                val ids = data.sources.keys.toList()
                if (ids.isNotEmpty()) {
                    _sourceOptions.value = ids
                    if (_selectedSource.value !in ids) {
                        _selectedSource.value = ids.firstOrNull { it == "aharou" }
                            ?: ids.firstOrNull { it == "official" }
                            ?: ids.first()
                    }
                }
            }
        }
        // 已下载/已安装记录跨重启保留
        scope.launch {
            containerSettings.downloadedImagesFlow.collect { records ->
                _downloaded.value = records.associateBy { it.entryId }
            }
        }
        // 当前源下不可用的镜像集合（源切换或目录刷新后自动更新）
        scope.launch {
            combine(_imageCatalog, _selectedSource, _sourceOptions) { entries, sourceId, _ ->
                entries.filter {
                    try {
                        catalog.urlFor(it, sourceId, ContainerImageCatalog.CURRENT_ABI) == null
                    } catch (e: IllegalArgumentException) {
                        // 元数据校验错误在发起下载时明确展示，不冒充该源不提供镜像。
                        false
                    }
                }.map { it.id }.toSet()
            }.collect { _unavailableIds.value = it }
        }
        sweepOrphanDownloads()
    }

    /** 消耗一条删除被拒提示。 */
    fun clearDeleteBlocked() {
        _deleteBlocked.value = null
    }

    /** 启动时只清理无引用的成品和旧随机临时文件；稳定的 .part 仍可在重启后续传。 */
    private fun sweepOrphanDownloads() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                sweepLock.withLock {
                    val records = containerSettings.downloadedImagesForCleanup()
                    val profiles = containerSettings.customProfilesForCleanup()
                    if (records == null || profiles == null) {
                        FileLogger.w(TAG, "镜像或容器记录无法解析，跳过启动清理")
                        return@withLock
                    }
                    val keep = buildSet {
                        records.mapNotNullTo(this) { localPath(it.fileUri) }
                        profiles.mapNotNullTo(this) { (it.rootfsSource as? RootfsSource.LocalFile)?.uri?.let(::localPath) }
                    }
                    val dir = File(context.filesDir, "rootfs_images")
                    val result = sweepImageDownloads(dir, keep, activeDownloads)
                    if (result.deleted > 0) {
                        FileLogger.i(TAG, "清理未完成下载 ${result.deleted} 个，释放 ${result.bytes}B")
                    }
                }
            }.onFailure { FileLogger.w(TAG, "清理未完成下载失败", it) }
        }
    }

    /** 把 file:// uri 换算成本地路径（容器 rootfs 引用与下载记录都用这个口径比对）。 */
    private fun localPath(uriString: String): String? = runCatching {
        Uri.parse(uriString).path
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** 该文件是否已被某个自定义容器当作 rootfs 使用；命中返回容器名。 */
    private fun containerUsing(profiles: List<ContainerProfile>, fileUri: String): String? {
        val target = localPath(fileUri) ?: return null
        return profiles
            .firstOrNull { profile ->
                val uri = (profile.rootfsSource as? RootfsSource.LocalFile)?.uri ?: return@firstOrNull false
                localPath(uri) == target
            }
            ?.name
    }

    /** 切换全局下载源（官方/华为云/阿里云/腾讯云等）。 */
    fun setSource(sourceId: String) {
        _selectedSource.value = sourceId
    }

    /** 源显示名：按界面语言取目录 JSON 里定义的 name，跟随系统语言时按系统语言。 */
    fun sourceDisplayName(sourceId: String, languageTag: String?): String {
        val lang = languageTag?.takeIf { it.isNotBlank() } ?: java.util.Locale.getDefault().language
        val key = if (lang.startsWith("zh", ignoreCase = true)) "zh" else "en"
        return catalog.sourceName(sourceId, key) ?: sourceId
    }

    /** 开始下载镜像：按当前架构与全局源拼 URL，进度实时写入 [download]。 */
    fun startDownload(entry: ContainerImageEntry, sourceId: String) {
        if (_download.value is ContainerImageDownloadUiState.Downloading) return
        val url = try {
            catalog.urlFor(entry, sourceId, ContainerImageCatalog.CURRENT_ABI) ?: return
        } catch (e: IllegalArgumentException) {
            _download.value = ContainerImageDownloadUiState.Error(
                entry.id, e.message ?: context.getString(R.string.container_download_failed, "")
            )
            return
        }
        val suffix = when {
            url.endsWith(".tar.gz") -> "tar.gz"
            url.endsWith(".tar.xz") || url.endsWith(".txz") -> "tar.xz"
            url.endsWith(".tgz") -> "tgz"
            else -> "tar.gz"
        }
        val safeVersion = entry.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val fileName = "download_${entry.id}_${safeVersion}_src-${sourceId}.$suffix"
        downloadJob = scope.launch {
            if (!sweepLock.withLock { activeDownloads.add(fileName) }) return@launch
            _download.value =
                ContainerImageDownloadUiState.Downloading(entry.id, entry.name, entry.version, sourceId, 0, 0)
            try {
                val expectedSha256 = entry.sha256For(ContainerImageCatalog.CURRENT_ABI, sourceId)
                    .takeIf { sourceId in CHECKSUM_SOURCES || sourceId in entry.preinstalledPaths }
                val uri = downloader.downloadWithSpeed(url, fileName, expectedSha256) { read, total, speed ->
                    _downloadSpeedBytesPerSec.value = speed
                    _download.value = ContainerImageDownloadUiState.Downloading(
                        entry.id, entry.name, entry.version, sourceId, read, total, speed
                    )
                }
                // 下载完成即持久化记录，安装与否都保留，跨重启可见。版本一并记下：目录版本会随上游刷新，
                // 磁盘上的文件不会跟着变，靠它才能提示「有新版」而不是一直显示「已下载」。
                containerSettings.upsertDownloadedImage(
                    DownloadedImageRecord(entry.id, uri, version = entry.version)
                )
                _download.value =
                    ContainerImageDownloadUiState.Done(entry.id, entry.name, entry.version, uri)
            } catch (e: kotlinx.coroutines.CancellationException) {
                _download.value = ContainerImageDownloadUiState.Idle
                throw e
            } catch (e: Exception) {
                _download.value = ContainerImageDownloadUiState.Error(
                    entry.id,
                    e.message ?: context.getString(R.string.container_download_failed, "")
                )
            } finally {
                _downloadSpeedBytesPerSec.value = 0L
                withContext(NonCancellable) { sweepLock.withLock { activeDownloads.remove(fileName) } }
            }
        }
    }

    /** 取消正在进行的下载，保留可续传的部分文件。 */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    /**
     * 把已下载的镜像作为自定义 profile 导入容器列表（可重复导入，每次新建 profile），
     * 后续流程与手动导入一致。
     */
    fun importDownloaded(entryId: String, fileUri: String) {
        val entry = _imageCatalog.value.firstOrNull { it.id == entryId } ?: return
        val record = _downloaded.value[entryId]
        scope.launch {
            val profile = ContainerProfile(
                id = "custom-${System.currentTimeMillis()}",
                // 用**下载时**记录的版本命名：目录版本可能已被上游刷新，而磁盘上的文件不会跟着变
                name = entry.displayLabel(record?.version?.takeIf { it.isNotBlank() }),
                rootfsSource = RootfsSource.LocalFile(fileUri),
                shellPath = null,
                extraArgs = ContainerProfile.DEFAULT_PROOT_ARGS,
                isBuiltin = false
            )
            if (!containerSettings.upsertCustomProfile(profile)) {
                FileLogger.w(TAG, "容器配置无法写入，已取消导入镜像 $entryId")
                return@launch
            }
            // 保留已下载记录（含下载时的版本号，供「有新版」判定），仅标记已导入；UI 状态不消失。
            if (!containerSettings.upsertDownloadedImage(
                    DownloadedImageRecord(entryId, fileUri, version = record?.version.orEmpty(), installed = true)
                )) {
                FileLogger.w(TAG, "下载记录无法写入，未标记已导入：$entryId")
                return@launch
            }
            _download.value = ContainerImageDownloadUiState.Idle
        }
    }

    /**
     * 删除已下载的镜像：清记录 + 删下载文件（仅限 rootfs_images 目录，防误删）；若正在下载该条目先取消。
     * 已被导入为容器（rootfs 指向这个文件）时**拒绝删除**：否则那个容器永久报「布局缺失」，只能靠
     * 手工改库救。要连容器一起删是另一档操作（需二次确认），不在这里静默做。
     */
    fun deleteDownloaded(entryId: String) {
        val record = _downloaded.value[entryId] ?: return
        if ((_download.value as? ContainerImageDownloadUiState.Downloading)?.entryId == entryId) {
            cancelDownload()
        }
        scope.launch {
            val profiles = containerSettings.customProfilesForCleanup()
            if (profiles == null) {
                FileLogger.w(TAG, "容器配置无法解析，已取消删除镜像 $entryId")
                return@launch
            }
            containerUsing(profiles, record.fileUri)?.let { owner ->
                _deleteBlocked.value = owner
                FileLogger.w(TAG, "拒绝删除镜像 $entryId：已被容器「$owner」使用")
                return@launch
            }
            runCatching {
                val file = File(Uri.parse(record.fileUri).path ?: return@runCatching)
                if (file.parentFile?.name == "rootfs_images") file.delete()
            }
            if (!containerSettings.removeDownloadedImage(entryId)) {
                FileLogger.w(TAG, "删除后下载记录无法写入：$entryId")
            }
        }
    }

    /**
     * 批量删除已下载的镜像：逐个删磁盘文件（同上仅限 rootfs_images 目录），
     * 记录只写回一次——逐条删除会让 DataStore 每条发射一次，列表跟着刷新 N 遍。
     * 正在下载的目标条目先取消；被容器占用的条目跳过并提示。
     */
    fun deleteDownloaded(entryIds: Collection<String>) {
        val targets = entryIds.filter { it.isNotBlank() }.distinct()
            .mapNotNull { id -> _downloaded.value[id]?.let { id to it } }
        if (targets.isEmpty()) return
        val downloading = (_download.value as? ContainerImageDownloadUiState.Downloading)?.entryId
        if (downloading != null && targets.any { it.first == downloading }) cancelDownload()
        scope.launch {
            val profiles = containerSettings.customProfilesForCleanup()
            if (profiles == null) {
                FileLogger.w(TAG, "容器配置无法解析，已取消批量删除镜像")
                return@launch
            }
            val inUse = profiles.mapNotNull { profile ->
                (profile.rootfsSource as? RootfsSource.LocalFile)?.let { src -> localPath(src.uri)?.let { it to profile.name } }
            }
            val (removable, blocked) = targets.partition { (_, record) ->
                val path = localPath(record.fileUri)
                inUse.none { path != null && it.first == path }
            }
            removable.forEach { (_, record) ->
                runCatching {
                    val file = File(Uri.parse(record.fileUri).path ?: return@runCatching)
                    if (file.parentFile?.name == "rootfs_images") file.delete()
                }
            }
            if (removable.isNotEmpty() &&
                !containerSettings.removeDownloadedImages(removable.map { it.first })
            ) {
                FileLogger.w(TAG, "批量删除后下载记录无法写入：${removable.size} 条")
            }
            if (blocked.isNotEmpty()) {
                val names = blocked.mapNotNull { (_, record) ->
                    val path = localPath(record.fileUri)
                    inUse.firstOrNull { path != null && it.first == path }?.second
                }.distinct()
                _deleteBlocked.value = names.joinToString("、")
                FileLogger.w(TAG, "拒绝删除 ${blocked.size} 个镜像：已被容器 ${names.joinToString(", ")} 使用")
            }
        }
    }

    private companion object {
        const val TAG = "ContainerImageController"

        /** 旧清单只在官方与自建源校验；新清单的来源专属摘要不受此限制。 */
        val CHECKSUM_SOURCES = setOf("official", "aharou")
    }
}

private const val LEGACY_IMAGE_NAME = """download_.+_.+_[0-9]+\.(?:tar\.gz|tar\.xz|tgz)"""
private const val STABLE_IMAGE_NAME = """download_.+_.+_(?:[0-9]+|src-[A-Za-z0-9-]+)\.(?:tar\.gz|tar\.xz|tgz)"""
private val imageDownloadName = Regex(STABLE_IMAGE_NAME)
private val legacyPartialImageName = Regex(
    """\.($LEGACY_IMAGE_NAME)\.[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.part"""
)

internal data class ImageSweepResult(val deleted: Int, val bytes: Long)

internal fun sweepImageDownloads(
    dir: File,
    keep: Set<String>,
    activeDownloads: Set<String>,
    delete: (File) -> Boolean = File::delete
): ImageSweepResult {
    var deleted = 0
    var bytes = 0L
    for (file in dir.listFiles().orEmpty()) {
        val name = file.name
        val target = if (imageDownloadName.matches(name)) name else {
            legacyPartialImageName.matchEntire(name)?.groupValues?.get(1) ?: continue
        }
        if (target in activeDownloads || file.absolutePath in keep || !file.isFile) continue
        val size = file.length()
        if (delete(file)) {
            deleted++
            bytes += size
        }
    }
    return ImageSweepResult(deleted, bytes)
}
