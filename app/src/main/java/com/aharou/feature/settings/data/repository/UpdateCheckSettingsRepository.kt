package com.aharou.feature.settings.data.repository

import android.content.Context
import com.aharou.feature.settings.data.remote.UpdateCheckResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** 更新通道：正式版（仅正式版）/ 测试版（仅测试包，含 beta 与 RC）。 */
enum class UpdateChannel {
    STABLE, LATEST
}

/** 最近一次版本检查的状态；[NONE] 表示这台设备上还从未检查过。 */
enum class VersionCheckState { NONE, UP_TO_DATE, NEW_VERSION, ERROR }

/**
 * 设置页展示用的检查结果快照：[latestVersion] 只在 [VersionCheckState.NEW_VERSION] 时有值 ——
 * 检查失败或从未检查时给 null，界面据此显示「检查失败 / 未检查」，而不是一个猜出来的版本号。
 */
data class VersionCheckSnapshot(
    val state: VersionCheckState = VersionCheckState.NONE,
    val latestVersion: String? = null
)

internal data class UpdatePreferences(
    val check: Boolean, val download: Boolean, val install: Boolean, val channel: UpdateChannel
)

internal fun checkDue(now: Long, last: Long, retry: Boolean): Boolean {
    val interval = if (retry) 5 * 60_000L else 2 * 60 * 60_000L
    return last <= 0L || now < last || now - last >= interval
}

@Singleton
class UpdateCheckSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences("update_check_prefs", Context.MODE_PRIVATE)

    /** 自动检查更新开关，默认开启。 */
    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
            _preferences.value = preferencesNow()
        }

    /** 更新通道，默认正式版。 */
    var channel: UpdateChannel
        get() = prefs.getString(KEY_CHANNEL, null)
            ?.let { runCatching { UpdateChannel.valueOf(it) }.getOrNull() }
            ?: UpdateChannel.STABLE
        set(value) {
            if (channel == value) return
            prefs.edit().putString(KEY_CHANNEL, value.name)
                .remove(KEY_LAST_RESULT_STATE).remove(KEY_LAST_RESULT_TAG).apply()
            _lastCheckSnapshot.value = VersionCheckSnapshot()
            _preferences.value = preferencesNow()
        }

    /** 自动下载更新包：检测到新版本就在后台下好，用户只需点一下安装。默认开启。 */
    var autoDownloadEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_DOWNLOAD, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_DOWNLOAD, value).apply()
            _preferences.value = preferencesNow()
        }

    /**
     * 下载后空闲时自动安装（使用已授权的 root 或 Shizuku），默认关闭。
     * 注意：覆盖安装自己会重启 App，且 Android 侧无法回退到上一版。
     */
    var autoInstallEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_INSTALL, false)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_INSTALL, value).apply()
            _preferences.value = preferencesNow()
        }

    /** 已下载好的更新包版本 tag（跨进程重启复用，避免重复下载同一版本）。 */
    var downloadedTag: String?
        get() = prefs.getString(KEY_DOWNLOADED_TAG, null)
        set(value) {
            prefs.edit().putString(KEY_DOWNLOADED_TAG, value).commit()
        }

    /** 已下载好的更新包路径。 */
    var downloadedPath: String?
        get() = prefs.getString(KEY_DOWNLOADED_PATH, null)
        set(value) {
            prefs.edit().putString(KEY_DOWNLOADED_PATH, value).commit()
        }

    private fun preferencesNow() = UpdatePreferences(autoCheckEnabled, autoDownloadEnabled, autoInstallEnabled, channel)
    private val _preferences = MutableStateFlow(preferencesNow())
    internal val preferences = _preferences.asStateFlow()

    fun shouldCheck(now: Long = System.currentTimeMillis()): Boolean =
        prefs.getString(KEY_CHECK_SCOPE, null) != checkScope() ||
            checkDue(now, prefs.getLong(KEY_LAST_CHECKED_AT, 0L), prefs.getBoolean(KEY_RETRY, false))

    private fun checkScope() = "${channel.name}:${currentVersionName()}"

    fun markCheck(retry: Boolean) {
        prefs.edit().putString(KEY_CHECK_SCOPE, checkScope())
            .putLong(KEY_LAST_CHECKED_AT, System.currentTimeMillis()).putBoolean(KEY_RETRY, retry).apply()
    }

    // 覆盖安装会立即终止本进程，提交前先落盘，重启时不能再次静默安装同一包。
    fun claimSilentInstall(digest: String): Boolean {
        if (prefs.getString(KEY_INSTALL_DIGEST, null) == digest) return false
        return prefs.edit().putString(KEY_INSTALL_DIGEST, digest).commit()
    }

    /**
     * 最近一次已提示过的版本 tag。自动检查为同一版本不再重复弹窗（用户点「稍后」后不该被
     * 反复打扰）；手动检查不受此限。
     */
    var lastNotifiedTag: String?
        get() = prefs.getString(KEY_LAST_NOTIFIED_TAG, null)
        set(value) {
            prefs.edit().putString(KEY_LAST_NOTIFIED_TAG, value).commit()
        }

    /** 安装新版后，旧版本记录的“有更新”不能继续显示为当前结果。 */
    private val _lastCheckSnapshot = MutableStateFlow(
        if (prefs.getString(KEY_CHECK_SCOPE, null) == checkScope()) readCheckSnapshot() else VersionCheckSnapshot()
    )
    val lastCheckSnapshot: StateFlow<VersionCheckSnapshot> = _lastCheckSnapshot.asStateFlow()

    private fun readCheckSnapshot(): VersionCheckSnapshot = VersionCheckSnapshot(
        state = prefs.getString(KEY_LAST_RESULT_STATE, null)
            ?.let { runCatching { VersionCheckState.valueOf(it) }.getOrNull() }
            ?: VersionCheckState.NONE,
        latestVersion = prefs.getString(KEY_LAST_RESULT_TAG, null)
    )

    /** 当前安装包的 versionName（读 PackageManager），失败返回 "unknown"。 */
    fun currentVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

    /**
     * 记录最近一次检查结果，供设置页展示「最新版本 / 已是最新 / 检查失败」。
     * 用 commit() 同步落盘：刚检查完进程就被回收时，展示不该退回「未检查」。
     */
    private fun recordCheckSnapshot(result: UpdateCheckResult) {
        val state = when (result) {
            is UpdateCheckResult.UpToDate -> VersionCheckState.UP_TO_DATE
            is UpdateCheckResult.NewVersion -> VersionCheckState.NEW_VERSION
            is UpdateCheckResult.Error -> VersionCheckState.ERROR
        }
        val tag = (result as? UpdateCheckResult.NewVersion)?.info?.latestTag
        prefs.edit()
            .putString(KEY_LAST_RESULT_STATE, state.name)
            .putString(KEY_LAST_RESULT_TAG, tag)
            .commit()
        _lastCheckSnapshot.value = VersionCheckSnapshot(state, tag)
    }

    /**
     * 记录最近一次更新包下载用了哪个源，写到 `~/.aharou/last-update-download.json`。
     *
     * 放这里是因为它同时被挂进容器：出事时 agent（或用户）能直接看到「这次走的 cnb、还是
     * 回退到了反代或原链」——否则只能靠猜（下载只链是候选列表，失败会静默换下一个源）。
     */
    fun writeDownloadRecord(tag: String, sourceUrl: String, filePath: String) {
        runCatching {
            val dir = File(context.filesDir, "aharou").apply { mkdirs() }
            val obj = JSONObject().apply {
                put("tag", tag)
                put("sourceUrl", sourceUrl)
                put("fromCnb", sourceUrl.contains("cnb.cool"))
                put("filePath", filePath)
                put("time", java.time.LocalDateTime.now().toString())
            }
            File(dir, "last-update-download.json").writeText(obj.toString())
        }
    }

    /**
     * 把版本与更新信息写入 `~/.aharou/update-info.json`（宿主 filesDir/aharou/，容器内挂到
     * `/root/.aharou`），供容器内 AI 读取（当前版本、更新通道、最近检查时间、最新版本与逐版本更新日志）。
     * 写入失败静默，不影响检测流程。
     */
    fun writeUpdateInfo(currentVersion: String, channel: UpdateChannel, result: UpdateCheckResult) {
        recordCheckSnapshot(result)
        runCatching {
            val dir = File(context.filesDir, "aharou").apply { mkdirs() }
            val obj = JSONObject()
            obj.put("currentVersion", currentVersion)
            obj.put("channel", channel.name.lowercase())
            obj.put("lastCheckedAt", java.time.LocalDateTime.now().toString())
            when (result) {
                is UpdateCheckResult.UpToDate -> obj.put("hasUpdate", false)
                is UpdateCheckResult.NewVersion -> {
                    obj.put("hasUpdate", true)
                    obj.put("latestVersion", result.info.latestTag)
                    val updates = org.json.JSONArray()
                    result.info.updates.forEach { u ->
                        updates.put(
                            JSONObject().apply {
                                put("tag", u.tag)
                                put("changelog", u.changelog)
                            }
                        )
                    }
                    obj.put("updates", updates)
                }
                is UpdateCheckResult.Error -> {
                    obj.put("hasUpdate", false)
                    obj.put("error", result.message)
                }
            }
            File(dir, "update-info.json").writeText(obj.toString())
        }
    }

    private companion object {
        const val KEY_ENABLED = "auto_check_enabled"
        const val KEY_CHANNEL = "update_channel"
        const val KEY_CHECK_SCOPE = "check_scope"
        const val KEY_LAST_CHECKED_AT = "last_checked_at_ms"
        const val KEY_RETRY = "retry_update"
        const val KEY_INSTALL_DIGEST = "last_silent_digest"
        const val KEY_LAST_NOTIFIED_TAG = "last_notified_tag"
        const val KEY_AUTO_DOWNLOAD = "auto_download_enabled"
        const val KEY_AUTO_INSTALL = "auto_install_enabled"
        const val KEY_DOWNLOADED_TAG = "downloaded_update_tag"
        const val KEY_DOWNLOADED_PATH = "downloaded_update_path"
        const val KEY_LAST_RESULT_STATE = "last_check_result_state"
        const val KEY_LAST_RESULT_TAG = "last_check_result_tag"
    }
}
