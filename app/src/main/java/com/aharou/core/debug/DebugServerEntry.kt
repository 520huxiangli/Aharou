package com.aharou.core.debug

import android.content.Context
import android.content.pm.ApplicationInfo
import com.aharou.core.util.FileLogger
import java.io.File

/**
 * 调试服务器的 Android 接入点：唯一一处读 `ApplicationInfo` 判定构建类型的地方。
 *
 * **不会自动启动**——不挂在 Application 生命周期里，必须由调用方显式调用。建议接入方式
 * （放在 `AIEditorApp.onCreate()` 末尾即可，非调试构建会直接返回 null，不会有任何副作用）：
 *
 * ```kotlin
 * DebugServerEntry.startIfDebuggable(
 *     context = this,
 *     sessions = DebugSessionSource { limit ->
 *         // chatSessionDao 由外部注入（Application 里已有数据库实例）
 *         chatSessionDao.getAllOnce()
 *             .sortedByDescending { it.updatedAt }
 *             .take(limit)
 *             .map { DebugSessionInfo(it.id, it.title, it.updatedAt, it.model) }
 *     },
 * )
 * ```
 *
 * 启动后用 `adb forward tcp:5321 tcp:5321` 把手机端口映射到本机，再
 * `echo '{"jsonrpc":"2.0","id":1,"method":"ping"}' | nc 127.0.0.1 5321`。
 * 局域网直连（手机 IP:5321）需要 token：每次启动随机生成，写在 App 外部私有目录的
 * `debug-server-token.txt` 里（`/storage/emulated/0/Android/data/<包名>/files/debug-server-token.txt`），
 * 读过后按 `params.token` 传回。token 只写文件、不写日志。
 */
object DebugServerEntry {

    private const val TAG = "DebugServer"
    private const val TOKEN_FILE_NAME = "debug-server-token.txt"

    /**
     * 调试构建下启动服务器；release/beta 构建直接返回 null。
     *
     * 使用 `ApplicationInfo.FLAG_DEBUGGABLE` 而不是 `BuildConfig.DEBUG`：本项目没有开启
     * `buildFeatures.buildConfig`，没有 BuildConfig 可引用；FLAG_DEBUGGABLE 由 debug 构建的
     * `android:debuggable="true"` 决定，与「只有 debug 能启动」的语义一致。
     */
    fun startIfDebuggable(
        context: Context,
        sessions: DebugSessionSource,
        port: Int = DebugServer.DEFAULT_PORT,
    ): DebugServerHandle? {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return null

        val logs = DebugLogSource { maxLines -> DebugLogs.tailFromLatest(FileLogger.logDirectory(), maxLines) }
        val handle = DebugServer.start(debugBuild = true, sessions = sessions, logs = logs, port = port)
            ?: run {
                FileLogger.w(TAG, "调试服务器未能监听 0.0.0.0:$port（端口被占用），已跳过")
                return null
            }
        writeTokenFile(context, handle.token)
        FileLogger.i(
            TAG,
            "调试服务器已监听 0.0.0.0:${handle.port}；非回环请求需在 params.token 带上令牌（见 $TOKEN_FILE_NAME）",
        )
        return handle
    }

    private fun writeTokenFile(context: Context, token: String) {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        runCatching {
            File(dir, TOKEN_FILE_NAME).writeText(token, Charsets.UTF_8)
        }
    }
}
