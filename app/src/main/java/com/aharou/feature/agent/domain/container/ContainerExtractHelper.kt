package com.aharou.feature.agent.domain.container

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.aharou.core.util.FileLogger
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * rootfs 解压辅助：解压前可用空间检查、进度节流与导入 URI 大小估算。
 *
 * 拆出同包 helper 是为了避免 [ContainerInstaller] 超出 1000 行上限。
 */
internal object ContainerExtractHelper {
    private const val TAG = "ContainerInstaller"

    /** 解压进度回调最小时间间隔（毫秒）。 */
    const val PROGRESS_INTERVAL_MS = 150L

    /** 解压进度回调条目步长（满足任一阈值即回调）。 */
    const val PROGRESS_ENTRY_STEP = 200

    /** 内置/未知压缩包大小时的最低预留空间（MB）。 */
    private const val MIN_REQUIRED_SPACE_MB = 256L

    /** 压缩包粗略膨胀系数（tar.gz / tar.xz 展开后通常为原体积的 3~4 倍）。 */
    private const val EXPANSION_FACTOR = 3L

    /** 估算本地导入 URI 的原始字节数；取不到返回 -1。 */
    fun estimateUriSizeBytes(context: Context, uri: Uri): Long = runCatching {
        if (uri.scheme == "file") {
            return@runCatching uri.path?.let { File(it).length() }?.takeIf { it > 0L } ?: -1L
        }
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    /**
     * 解压前检查磁盘剩余空间：空间明显不足时立即以 [IllegalStateException] 失败（不重试），
     * 避免解压几万个文件到一半才报错留下半残目录。
     */
    fun ensureUsableSpace(destDir: File, archiveBytes: Long = -1L) {
        val probeDir = destDir.parentFile?.takeIf { it.exists() } ?: destDir
        val usableBytes = runCatching { probeDir.usableSpace }.getOrDefault(-1L)
        if (usableBytes < 0L) return
        val requiredBytes = if (archiveBytes > 0L) {
            maxOf(MIN_REQUIRED_SPACE_MB * 1024L * 1024L, archiveBytes * EXPANSION_FACTOR)
        } else {
            MIN_REQUIRED_SPACE_MB * 1024L * 1024L
        }
        if (usableBytes < requiredBytes) {
            val usableMb = usableBytes / (1024L * 1024L)
            val requiredMb = requiredBytes / (1024L * 1024L)
            FileLogger.e(TAG, "解压前磁盘空间不足：可用 ${usableMb}MB < 所需约 ${requiredMb}MB")
            throw IllegalStateException("可用磁盘空间不足（剩余 ${usableMb}MB，至少需要约 ${requiredMb}MB）")
        }
    }

    /** 打开导入的本地镜像流；返回 null 时明确抛异常，避免静默跳过解压并继续校验。 */
    fun openCustomRootfsStream(context: Context, uri: Uri, rawUri: String): InputStream =
        context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法打开导入的镜像文件：$rawUri")

    /** 解压 tar.gz / tar.xz 流到目标目录：先检查磁盘空间，并按 150ms 或每 200 条节流进度回调。 */
    fun extractTarStream(
        destDir: File,
        input: InputStream,
        format: ContainerInstaller.CompressedFormat,
        onProgress: (ContainerInitState) -> Unit,
        extractEntry: (File, TarArchiveInputStream, TarArchiveEntry) -> Unit
    ): Int {
        ensureUsableSpace(destDir)
        var processed = 0
        val startedAt = System.currentTimeMillis()
        val throttler = ProgressThrottler(onProgress)
        val decompressed = when (format) {
            ContainerInstaller.CompressedFormat.GZIP -> GZIPInputStream(input)
            ContainerInstaller.CompressedFormat.XZ -> XZCompressorInputStream(input)
        }
        decompressed.use { decompIn ->
            TarArchiveInputStream(decompIn).use { tarIn ->
                var entry: TarArchiveEntry? = tarIn.nextEntry
                while (entry != null) {
                    extractEntry(destDir, tarIn, entry)
                    processed++
                    throttler.onEntry(processed)
                    entry = tarIn.nextEntry
                }
            }
        }
        throttler.finish(processed)
        FileLogger.i(
            TAG,
            "解压到 ${destDir.absolutePath} 完成：$processed 个条目，耗时 ${System.currentTimeMillis() - startedAt}ms"
        )
        return processed
    }

    /** 进度节流器：按 [PROGRESS_INTERVAL_MS] 或每 [PROGRESS_ENTRY_STEP] 条通知一次，结束时补发末值。 */
    class ProgressThrottler(private val onProgress: (ContainerInitState) -> Unit) {
        private var lastEmitAtMs = 0L
        private var lastEmitCount = 0

        fun onEntry(processed: Int) {
            val now = System.currentTimeMillis()
            if (processed - lastEmitCount >= PROGRESS_ENTRY_STEP || now - lastEmitAtMs >= PROGRESS_INTERVAL_MS) {
                emit(processed, now)
            }
        }

        fun finish(processed: Int) {
            if (processed > lastEmitCount) {
                emit(processed, System.currentTimeMillis())
            }
        }

        private fun emit(processed: Int, now: Long) {
            lastEmitCount = processed
            lastEmitAtMs = now
            onProgress(ContainerInitState.ExtractingRootfs(processed))
        }
    }
}
