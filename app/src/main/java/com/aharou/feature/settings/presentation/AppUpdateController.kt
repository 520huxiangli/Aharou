package com.aharou.feature.settings.presentation

import com.aharou.core.util.FileLogger
import com.aharou.feature.settings.data.remote.UpdateApkDownloader
import com.aharou.feature.settings.data.remote.UpdateCheckResult
import com.aharou.feature.settings.data.remote.UpdateCheckService
import com.aharou.feature.settings.data.remote.UpdateDownloadSource
import com.aharou.feature.settings.data.remote.UpdateInfo
import com.aharou.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.aharou.feature.settings.data.repository.UpdatePreferences
import com.aharou.feature.settings.data.repository.VersionCheckState
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 检查结果属于进程，不属于某个弹窗；界面重建不能重复下载或安装。 */
@Singleton
class AppUpdateController @Inject constructor(
    private val settings: UpdateCheckSettingsRepository,
    private val service: UpdateCheckService,
    private val downloader: UpdateApkDownloader,
    private val gate: UpdateInstallGate,
    private val silent: UpdateSilentInstaller
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dialog = MutableStateFlow<UpdateCheckUiState>(UpdateCheckUiState.Idle)
    private val transfer = MutableStateFlow<UpdateDownloadUiState>(UpdateDownloadUiState.Idle)
    val checkState = dialog.asStateFlow()
    val downloadState = transfer.asStateFlow()
    internal val installer = UpdateInstallHelper(transfer)
    private var available: UpdateInfo? = null
    private var checking: Job? = null
    private var downloading: Job? = null
    private var waiting: Job? = null
    private var manualCheck = false
    private var deferredByUser = false
    private var automaticDownload = false
    private var preferences = settings.preferences.value

    init {
        scope.launch {
            settings.preferences.collect { next ->
                val old = preferences
                preferences = next
                if (next != old) preferencesChanged(old, next)
            }
        }
    }

    private fun preferencesChanged(old: UpdatePreferences, next: UpdatePreferences) {
        if (old.channel != next.channel) {
            checking?.cancel()
            checking = null
            manualCheck = false
            cancelDownload()
            available = null
            deferredByUser = false
            dialog.value = UpdateCheckUiState.Idle
            if (next.check) check(false, force = true)
            return
        }
        if (transfer.value is UpdateDownloadUiState.Installing) return
        if (!next.install) cancelPendingInstall()
        if (!next.download && old.download && automaticDownload && downloading?.isActive == true) cancelDownload()
        if (!old.check && next.check) check(false, force = true)
        val ready = transfer.value as? UpdateDownloadUiState.Ready
        if (!old.install && next.install) {
            deferredByUser = false
            if (ready != null && checking?.isActive != true) scheduleInstall(ready)
        }
        val downloadEnabled = !old.download && next.download
        val installEnabled = !old.install && next.install
        if ((downloadEnabled || installEnabled) && checking?.isActive != true) {
            val info = available
            when {
                ready != null -> Unit
                info == null && settings.lastCheckSnapshot.value.state == VersionCheckState.NEW_VERSION -> check(false, force = true)
                info != null && next.download -> startDownload(info, automatic = true)
                info != null && installEnabled -> restoreDownloaded(info)
            }
        }
    }

    fun check(manual: Boolean, force: Boolean = false) {
        if (transfer.value is UpdateDownloadUiState.Installing) return
        if (downloading?.isActive == true || waiting?.isActive == true) {
            if (manual) available?.let { dialog.value = it.asDialog() }
            return
        }
        if (checking?.isActive == true) {
            if (manual) {
                manualCheck = true
                dialog.value = UpdateCheckUiState.Checking
            }
            return
        }
        if (!manual && !force && (!settings.autoCheckEnabled || !settings.shouldCheck())) return
        val installAtStart = settings.autoInstallEnabled
        val channel = settings.channel
        val version = settings.currentVersionName()
        manualCheck = manual
        if (manual) dialog.value = UpdateCheckUiState.Checking
        checking = scope.launch {
            val result = try {
                service.checkForUpdate(version, channel)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                UpdateCheckResult.Error(error.javaClass.simpleName)
            }
            ensureActive()
            if (channel != settings.channel) return@launch
            val visible = manualCheck
            settings.writeUpdateInfo(version, channel, result)
            settings.markCheck(retry = result is UpdateCheckResult.Error)
            when (result) {
                is UpdateCheckResult.Error -> {
                    if (visible) dialog.value = UpdateCheckUiState.Error(result.message)
                    FileLogger.w("UpdateCheck", "check failed channel=$channel")
                }
                UpdateCheckResult.UpToDate -> {
                    available = null
                    transfer.value = UpdateDownloadUiState.Idle
                    dialog.value = if (visible) UpdateCheckUiState.UpToDate else UpdateCheckUiState.Idle
                }
                is UpdateCheckResult.NewVersion -> {
                    val info = result.info
                    val same = available?.let { it.latestTag == info.latestTag && it.apkAssetName == info.apkAssetName &&
                        it.apkAssetSize == info.apkAssetSize && it.apkAssetDigest == info.apkAssetDigest } == true
                    if (!same) {
                        transfer.value = UpdateDownloadUiState.Idle
                        if (info.latestTag != available?.latestTag) deferredByUser = false
                    }
                    available = info
                    val unattended = settings.autoDownloadEnabled && settings.autoInstallEnabled
                    val notify = settings.lastNotifiedTag != info.latestTag && !unattended
                    if (visible || notify || dialog.value is UpdateCheckUiState.NewVersion) {
                        settings.lastNotifiedTag = info.latestTag
                        dialog.value = info.asDialog()
                    }
                    val ready = transfer.value as? UpdateDownloadUiState.Ready
                    if (ready == null) {
                        if (settings.autoDownloadEnabled) startDownload(info, automatic = true)
                        else restoreDownloaded(info)
                    } else if (!installAtStart && settings.autoInstallEnabled && !deferredByUser) {
                        scheduleInstall(ready)
                    }
                }
            }
        }
    }

    private fun UpdateInfo.asDialog() = UpdateCheckUiState.NewVersion(
        latestTag, changelog, apkAssetName, apkAssetSize, apkAssetDigest
    )

    fun dismiss() {
        manualCheck = false
        dialog.value = UpdateCheckUiState.Idle
        deferredByUser = true
        cancelPendingInstall()
    }

    private fun cancelPendingInstall() {
        waiting?.cancel()
        val ready = transfer.value as? UpdateDownloadUiState.Ready ?: return
        if (ready.autoPending) transfer.compareAndSet(ready, ready.copy(autoPending = false))
    }

    fun cancelDownload() {
        if (transfer.value is UpdateDownloadUiState.Installing) return
        waiting?.cancel()
        downloading?.cancel()
        downloading = null
        transfer.value = UpdateDownloadUiState.Idle
    }

    fun download() {
        if (checking?.isActive == true || transfer.value is UpdateDownloadUiState.Ready) return
        deferredByUser = false
        available?.let { startDownload(it, automatic = false) }
    }

    private fun restoreDownloaded(info: UpdateInfo) {
        val path = settings.downloadedPath ?: return
        if (settings.downloadedTag != info.latestTag || downloading?.isActive == true) return
        val file = File(path)
        if (file.name != info.apkAssetName || (info.apkAssetSize <= 0 && info.apkAssetDigest.isNullOrBlank())) return
        automaticDownload = false
        downloading = scope.launch {
            val valid = withContext(Dispatchers.IO) {
                runCatching {
                    file.canonicalFile.parentFile == downloader.downloadDir().canonicalFile && file.isFile &&
                        (info.apkAssetSize <= 0 || file.length() == info.apkAssetSize) && downloader.matchesDigest(file, info.apkAssetDigest)
                }.getOrDefault(false)
            }
            if (valid && available === info) ready(file, info)
        }
    }

    private fun startDownload(info: UpdateInfo, automatic: Boolean) {
        if (downloading?.isActive == true || transfer.value is UpdateDownloadUiState.Installing) return
        val channel = settings.channel
        automaticDownload = automatic
        transfer.value = UpdateDownloadUiState.Resolving
        downloading = scope.launch {
            try {
                var target = info
                if (info.apkAssetName.isNullOrBlank()) {
                    val fresh = service.checkForUpdate(settings.currentVersionName(), channel)
                    ensureActive()
                    if (channel != settings.channel) return@launch
                    target = (fresh as? UpdateCheckResult.NewVersion)?.info ?: error("APK_NOT_READY")
                    if (target.latestTag != info.latestTag) error("RELEASE_CHANGED")
                    available = target
                    if (dialog.value is UpdateCheckUiState.NewVersion) dialog.value = target.asDialog()
                }
                val name = target.apkAssetName?.takeIf { it.isNotBlank() } ?: error("APK_NOT_READY")
                var source = ""
                val file = downloader.download(
                    candidates = UpdateDownloadSource.candidates(target.latestTag, name),
                    fileName = name, expectedSize = target.apkAssetSize, expectedSha256 = target.apkAssetDigest,
                    onSource = { url ->
                        source = url
                        transfer.update { if (isActive) UpdateDownloadUiState.Downloading(0, target.apkAssetSize, url) else it }
                    },
                    onProgress = { read, total ->
                        transfer.update { if (isActive) UpdateDownloadUiState.Downloading(read, total, source) else it }
                    }
                )
                ensureActive()
                if (channel != settings.channel || available !== target) return@launch
                if (automatic && !settings.autoDownloadEnabled) {
                    transfer.value = UpdateDownloadUiState.Idle
                    return@launch
                }
                settings.downloadedTag = target.latestTag
                settings.downloadedPath = file.absolutePath
                if (source.isNotBlank()) settings.writeDownloadRecord(target.latestTag, source, file.absolutePath)
                FileLogger.i("UpdateDownload", "tag=${target.latestTag} automatic=$automatic cached=${source.isBlank()}")
                ready(file, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (settings.channel != channel) return@launch
                settings.markCheck(retry = true)
                transfer.value = UpdateDownloadUiState.Failed(e.message)
                if (!deferredByUser && settings.lastNotifiedTag != info.latestTag) {
                    settings.lastNotifiedTag = info.latestTag
                    dialog.value = info.asDialog()
                }
                FileLogger.w("UpdateDownload", "failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun ready(file: File, info: UpdateInfo) {
        installer.prepare(file.absolutePath, info.latestTag, false)
        val request = transfer.value as? UpdateDownloadUiState.Ready ?: return
        if (settings.autoInstallEnabled && !deferredByUser) scheduleInstall(request)
    }

    fun claim(request: UpdateDownloadUiState.Ready): String? = installer.claim(request)?.also { waiting?.cancel() }

    private fun scheduleInstall(ready: UpdateDownloadUiState.Ready) {
        val info = available ?: return
        val channel = settings.channel
        if (waiting?.isActive == true || ready.installError != null) return
        val request = ready.copy(autoPending = true)
        if (!transfer.compareAndSet(ready, request)) return
        waiting = scope.launch {
            try {
                gate.awaitIdle()
                val prepared = silent.prepare(request.apkPath, channel, info.apkAssetDigest)
                ensureActive()
                if (!settings.autoInstallEnabled || settings.channel != channel || available !== info) return@launch
                val digest = when (prepared) {
                    UpdatePreparation.AlreadyInstalled -> {
                        transfer.compareAndSet(request, UpdateDownloadUiState.Idle)
                        if (dialog.value is UpdateCheckUiState.NewVersion) dialog.value = UpdateCheckUiState.UpToDate
                        return@launch
                    }
                    is UpdatePreparation.Failed -> {
                        installFailed(request, prepared.code)
                        return@launch
                    }
                    is UpdatePreparation.Verified -> prepared.digest
                }
                gate.awaitIdle()
                if (!settings.autoInstallEnabled || deferredByUser || settings.channel != channel || available !== info) return@launch
                if (!installer.beginSilent(request)) return@launch
                // 已提交安装后开关变化不能再释放给第二个安装器。
                waiting = null
                var failure: String? = null
                installer.install(request, failureCode = { failure }) {
                    if (!settings.claimSilentInstall(digest)) {
                        failure = "ALREADY_ATTEMPTED"
                    } else {
                        failure = try {
                            silent.install(request.apkPath, digest)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.javaClass.simpleName
                        }
                    }
                    failure == null
                }
                val fallback = transfer.value as? UpdateDownloadUiState.Ready
                if (fallback?.requestId == request.requestId) {
                    if (settings.channel != channel) transfer.compareAndSet(fallback, UpdateDownloadUiState.Idle)
                    else installFailed(fallback, failure ?: "INSTALL_ERROR")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                installFailed(request, e.javaClass.simpleName)
            }
        }
    }

    private fun installFailed(request: UpdateDownloadUiState.Ready, reason: String) {
        if (!transfer.compareAndSet(request, request.copy(installError = reason, autoPending = false))) return
        FileLogger.w("UpdateInstall", "silent failed: $reason")
        if (reason != "ALREADY_ATTEMPTED") available?.let {
            settings.lastNotifiedTag = it.latestTag
            dialog.value = it.asDialog()
        }
    }
}
