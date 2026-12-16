package com.aharou.feature.settings.presentation

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import com.aharou.core.util.FileLogger
import com.aharou.core.util.shellQuote
import com.aharou.feature.agent.domain.shell.HostShellManager
import com.aharou.feature.agent.domain.shell.HostShellMode
import com.aharou.feature.agent.domain.shell.SHELL_EXIT_TIMEOUT
import com.aharou.feature.agent.domain.shell.ShellCommandResult
import com.aharou.feature.agent.domain.shizuku.ShizukuShellService
import com.aharou.feature.settings.data.remote.sha256Hex
import com.aharou.feature.settings.data.repository.UpdateChannel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

internal fun stagedUpdateCommand(path: String, digest: String): String {
    require(digest.matches(Regex("[0-9a-f]{64}")))
    // 安装自身会终止 App，清理由持有临时文件的宿主 shell 负责。
    return """
        umask 077
        dir=${'$'}(mktemp -d /data/local/tmp/aharou-update.XXXXXXXX) || exit 71
        apk="${'$'}dir/update.apk"
        trap 'rm -f "${'$'}apk"; rmdir "${'$'}dir"' EXIT
        cp ${shellQuote(path)} "${'$'}apk" || exit 72
        sum=${'$'}(sha256sum "${'$'}apk") || exit 73
        [ "${'$'}{sum%% *}" = "$digest" ] || exit 74
        size=${'$'}(stat -c %s "${'$'}apk") || exit 75
        pm install -r -S "${'$'}size" < "${'$'}apk"
    """.trimIndent()
}

internal fun installFailure(result: ShellCommandResult): String? {
    val error = Regex("\\bINSTALL_(?:FAILED|PARSE_FAILED)_[A-Z0-9_]+\\b").find(result.output)?.value
    if (error != null) return error
    if (result.exitCode == 0 && result.output.lineSequence().any { it.trim() == "Success" } &&
        !result.output.contains("Failure", ignoreCase = true)) return null
    return when (result.exitCode) {
        71 -> "STAGING_DIR"
        72 -> "APK_COPY"
        73, 74 -> "APK_SHA256"
        75 -> "APK_SIZE"
        SHELL_EXIT_TIMEOUT, ShizukuShellService.EXIT_TIMEOUT -> "INSTALL_TIMEOUT"
        else -> "PM_EXIT_${result.exitCode}"
    }
}

internal sealed interface UpdatePreparation {
    data class Verified(val digest: String) : UpdatePreparation
    data class Failed(val code: String) : UpdatePreparation
    data object AlreadyInstalled : UpdatePreparation
}

class UpdateSilentInstaller @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val hostShell: HostShellManager
) {
    @Suppress("DEPRECATION")
    private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    internal suspend fun prepare(path: String, channel: UpdateChannel, expectedHash: String?): UpdatePreparation = withContext(Dispatchers.IO) {
        val file = File(path)
        val pm = context.packageManager
        val apk = pm.getPackageArchiveInfo(path, 0) ?: return@withContext UpdatePreparation.Failed("INVALID_APK")
        val target = if (channel == UpdateChannel.STABLE) "com.aharou.agent" else "com.aharou.agent.beta"
        if (apk.packageName != target) return@withContext UpdatePreparation.Failed("PACKAGE_MISMATCH")
        val installed = try { pm.getPackageInfo(target, 0) } catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
        if (installed != null && apk.code() <= installed.code()) return@withContext UpdatePreparation.AlreadyInstalled
        val digest = sha256Hex(file)
        if (!expectedHash.isNullOrBlank() && !digest.equals(expectedHash, true)) return@withContext UpdatePreparation.Failed("APK_SHA256")
        if (hostShell.ensureMode() == HostShellMode.UNAVAILABLE) return@withContext UpdatePreparation.Failed("SHIZUKU_UNAVAILABLE")
        UpdatePreparation.Verified(digest)
    }

    internal suspend fun install(path: String, digest: String): String? {
        val result = hostShell.run(stagedUpdateCommand(path, digest), 120_000L)
        val failure = installFailure(result)
        FileLogger.i("UpdateInstall", "backend=${result.backend} exit=${result.exitCode} status=${failure ?: "OK"}")
        return failure
    }
}
