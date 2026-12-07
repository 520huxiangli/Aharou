package com.aharou.feature.browser

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 浏览器截图缓存目录（`cacheDir/browser_screenshots`）的容量清理器。
 *
 * 自动化多步循环每次视觉动作与显式截图都会写一张 JPEG，长跑会话若不回收会持续吃满缓存区；
 * 每隔固定写入次数在后台按修改时间裁剪，既不阻塞当前截图返回，也把磁盘占用锁在固定上界。
 */
internal object BrowserScreenshotCleaner {

    const val DEFAULT_MAX_KEEP = 60
    private const val CLEANUP_EVERY_N_WRITES = 5

    private val writeCounter = AtomicInteger(0)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 记录一次截图写入；达到批次阈值或首次写入时异步触发目录裁剪。 */
    fun onScreenshotWritten(dir: File, maxKeep: Int = DEFAULT_MAX_KEEP) {
        val count = writeCounter.incrementAndGet()
        if (count == 1 || count % CLEANUP_EVERY_N_WRITES == 0) {
            cleanupScope.launch {
                pruneNow(dir, maxKeep)
            }
        }
    }

    /** 立即按修改时间倒序保留最近 [maxKeep] 张截图，删除更早的文件（供后台任务与单测直接调用）。 */
    fun pruneNow(dir: File, maxKeep: Int = DEFAULT_MAX_KEEP): Int {
        if (!dir.isDirectory) return 0
        val keep = maxKeep.coerceAtLeast(0)
        val files = dir.listFiles { f -> f.isFile } ?: return 0
        if (files.size <= keep) return 0
        val sortedNewestFirst = files.sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name },
        )
        var deleted = 0
        for (i in keep until sortedNewestFirst.size) {
            if (runCatching { sortedNewestFirst[i].delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        return deleted
    }
}
