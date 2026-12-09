package com.aharou.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.aharou.core.util.FileLogger

/**
 * 每次启动往日志里写一行运行环境：机型 / Android 版本 / 总内存 / 可用内存 / 堆上限。
 *
 * ## 为什么单独写这一行
 *
 * 用户发来的日志里如果只写「卡了」「崩了」，排查时最难补的信息就是「什么机器、多少内存」——
 * 同样是重渲染，8GB 旗舰机和 3GB 老机型的表现完全不同，而这类差异在日志里往往是隐形的。
 * 启动时固定写一行，事后不必再回头问用户。
 *
 * ## 边界
 *
 * - 只写机型/ROM/内存这类公开信息，**不含**任何设备标识（IMEI、序列号、账号、Android ID）；
 * - 只写本地日志，不上传；
 * - 任何一步失败都静默（诊断信息不能反过来拖垮启动）。
 */
object EnvironmentBanner {

    private const val TAG = "Env"

    /**
     * 写环境横幅。
     *
     * 只在启动时调一次；`memoryClass` / `largeMemoryClass` 是厂商给进程的堆上限（后者是开了
     * largeHeap 后的真实上限），比 `Runtime.maxMemory()` 更能解释某些 ROM 上的 OOM 差异。
     */
    fun log(context: Context) {
        runCatching {
            val mb = 1024L * 1024L
            val rt = Runtime.getRuntime()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
            FileLogger.i(
                TAG,
                "[Env] device=${Build.MANUFACTURER}/${Build.MODEL} " +
                    "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} " +
                    "rom=${Build.DISPLAY} abi=${Build.SUPPORTED_ABIS.joinToString("|")} " +
                    "cores=${rt.availableProcessors()} " +
                    "totalRamMB=${memoryInfo.totalMem / mb} availRamMB=${memoryInfo.availMem / mb} " +
                    "lowMemory=${memoryInfo.lowMemory} " +
                    "heapMaxMB=${rt.maxMemory() / mb} " +
                    "memoryClassMB=${am?.memoryClass ?: -1} largeMemoryClassMB=${am?.largeMemoryClass ?: -1}"
            )
        }.onFailure {
            // 环境横幅失败不影响任何功能。
            runCatching { FileLogger.w(TAG, "环境横幅写入失败", it) }
        }
    }
}
