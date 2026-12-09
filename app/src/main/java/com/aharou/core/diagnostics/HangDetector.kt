package com.aharou.core.diagnostics

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.aharou.core.util.FileLogger
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 主线程卡死看门狗：3 秒一拍心跳，超过 6 秒没落地就把主线程栈写进独立的 stall 日志。
 *
 * ## 为什么需要它
 *
 * 用户报「界面卡住不动」时，日志里往往只有卡住之后那一刻的痕迹，甚至什么都没有——主线程被一段
 * 同步 IO 或死锁占住时，业务日志一行也写不出来。事后拿到的就是「操作到某一步，然后没了」。
 * 这里用一个不经过主线程的后台线程盯着心跳，卡住的第一时间就把当时的调用栈落盘，事后能直接看到
 * 卡在哪个方法的哪一行。
 *
 * ## 时钟选型
 *
 * 全部用 [SystemClock.uptimeMillis]（单调时钟）。墙上时间会在深睡/校时后跳变，一次网络校时就能
 * 造出一个「卡死十几亿毫秒」的假记录——这是同类实现踩过的坑，这里从一开始就避开。
 *
 * ## 误报兜底
 *
 * 进程被系统冻结（cached-app freezer）、调试器挂起时，看门狗线程自己也会停；恢复后同样是一个
 * 巨大的心跳间隔，但那不是主线程卡住。因此看门狗自己的 tick 间隔超过 [WATCHDOG_SUSPENDED_MS]、
 * 或心跳间隔超过 [MAX_PLAUSIBLE_GAP_MS] 时，只重置基线、不记记录。
 *
 * ## 边界
 *
 * - **同一卡死只记一次**：进入卡死时置位，心跳恢复（间隔回到阈值内）才清除；
 * - 失败全静默：抓栈、写文件任何一步抛错都吞掉，绝不因诊断本身影响 App；
 * - 不上传、不发网络请求，只写本地文件（与主日志同目录：`logs/stall-yyyy-MM-dd.txt`）。
 */
object HangDetector {

    private const val TAG = "HangDetector"

    /** 心跳节奏。3 秒一次，开销可忽略（一次 postDelayed + 一次原子写）。 */
    private const val HEARTBEAT_INTERVAL_MS = 3_000L

    /** 心跳超过这个间隔未落地即视为卡死。给系统调度抖动留余量，6 秒以上用户能明确感知。 */
    private const val HANG_THRESHOLD_MS = 6_000L

    /** 看门狗自身 tick 间隔超过它，说明整个进程被冻住了，这段时间不算主线程卡死。 */
    private const val WATCHDOG_SUSPENDED_MS = 30_000L

    /** 超过这个心跳间隔的「卡死」已不可能是看门狗能观察到的真实卡顿（早被 ANR 杀了），按冻结处理。 */
    private const val MAX_PLAUSIBLE_GAP_MS = 5 * 60_000L

    /** 每次最多写多少帧：够走出 Compose 的文本布局与测量栈，又不至于把文件写爆。 */
    private const val STACK_DEPTH = 120

    /** 看门狗观察 tick 的间隔；比心跳细，保证卡死后 1 秒内就能发现。 */
    private const val WATCH_INTERVAL_MS = 1_000L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val started = AtomicBoolean(false)
    private val lastHeartbeatAt = AtomicLong(0L)
    private val inHang = AtomicBoolean(false)
    /** 记录次数，仅用于日志/测试观察，不参与任何判定。 */
    private val recordedCount = AtomicLong(0L)

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    /** 已记录的卡死次数（本进程）。 */
    val hangCount: Long get() = recordedCount.get()

    /**
     * 启动看门狗。幂等；在 [android.app.Application.onCreate] 调用即可。
     *
     * 必须在主线程调用：第一次心跳要落在主线程上，否则基线时间拿不到。
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        runCatching {
            lastHeartbeatAt.set(SystemClock.uptimeMillis())
            scheduleHeartbeat()
            thread(name = "hang-watchdog", isDaemon = true) { watchLoop() }
            Log.i(TAG, "主线程卡死看门狗已启动，阈值 ${HANG_THRESHOLD_MS}ms")
        }.onFailure {
            // 看门狗起不来也不能影响启动。
            Log.w(TAG, "启动卡死看门狗失败", it)
        }
    }

    /** 主线程心跳：每次落地刷新时间戳，再排下一次。 */
    private fun scheduleHeartbeat() {
        mainHandler.postDelayed({
            runCatching {
                lastHeartbeatAt.set(SystemClock.uptimeMillis())
                scheduleHeartbeat()
            }
        }, HEARTBEAT_INTERVAL_MS)
    }

    private fun watchLoop() {
        var lastTickAt = SystemClock.uptimeMillis()
        while (true) {
            try {
                Thread.sleep(WATCH_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            runCatching {
                val now = SystemClock.uptimeMillis()
                val tickGap = now - lastTickAt
                lastTickAt = now
                val gap = now - lastHeartbeatAt.get()
                if (tickGap > WATCHDOG_SUSPENDED_MS || gap > MAX_PLAUSIBLE_GAP_MS) {
                    // 进程被整体冻结/挂起：这段时间谁都没跑，不能算主线程卡死。重置基线。
                    lastHeartbeatAt.set(now)
                    inHang.set(false)
                    return@runCatching
                }
                if (gap >= HANG_THRESHOLD_MS) {
                    if (inHang.compareAndSet(false, true)) recordStall(gap)
                } else {
                    // 心跳恢复：本次卡死结束，下一次重新计一次。
                    inHang.set(false)
                }
            }.onFailure { Log.w(TAG, "卡死检测循环异常（忽略）", it) }
        }
    }

    /** 抓一次主线程栈写进当天 stall 文件。只写一次；失败不外抛。 */
    private fun recordStall(durationMs: Long) {
        runCatching {
            val stack = Looper.getMainLooper().thread.stackTrace
            // 主线程停在 nativePollOnce 说明它只是闲着没跑到心跳，不是卡死（例如刚被冻结恢复）。
            val top = stack.firstOrNull()
            if (top != null && top.className == "android.os.MessageQueue" && top.methodName == "nativePollOnce") {
                return
            }
            val dir = FileLogger.logDirectory() ?: return
            val now = Date()
            val builder = StringBuilder()
            builder.append("===== STALL @ ${timestampFormat.format(now)} durationMs=$durationMs =====\n")
            builder.append("thread: main\n")
            stack.take(STACK_DEPTH).forEach { builder.append("  at $it\n") }
            builder.append("\n")
            FileOutputStream(File(dir, "stall-${dateFormat.format(now)}.txt"), true).use { out ->
                out.write(builder.toString().toByteArray())
            }
            recordedCount.incrementAndGet()
            Log.w(TAG, "主线程卡死 ${durationMs}ms，栈已写入 stall 日志")
        }.onFailure { Log.w(TAG, "记录卡死栈失败（忽略）", it) }
    }
}
