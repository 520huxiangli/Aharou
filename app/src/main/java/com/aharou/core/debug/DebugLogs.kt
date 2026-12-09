package com.aharou.core.debug

import java.io.File
import java.io.RandomAccessFile

/**
 * 读日志文件尾部的工具。给 `get_log_tail` 用，也给接入方在 [DebugLogSource] 里复用。
 *
 * 只按「最后修改时间最新的日志文件」读，不接收客户端给的任意路径——调试口不该变成任意文件读取。
 */
object DebugLogs {

    /** 最多读文件末尾这么多字节：足够覆盖几千行，又不会把 32MB 上限的日志整份读上堆。 */
    private const val TAIL_BYTES = 512 * 1024

    /** 目录下最后修改时间最新的 `log-*.txt`；目录为空或不存在时返回 null。 */
    fun latestLogFile(directory: File?): File? {
        if (directory == null || !directory.isDirectory) return null
        return directory.listFiles { file -> file.isFile && file.name.startsWith("log-") && file.name.endsWith(".txt") }
            ?.maxByOrNull { it.lastModified() }
    }

    /** 读 [file] 末尾最多 [maxLines] 行；文件不存在/读失败返回空串，不抛异常。 */
    fun tail(file: File?, maxLines: Int): String {
        if (file == null || !file.isFile) return ""
        val lineLimit = maxLines.coerceAtLeast(1)
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                val readStart = (length - TAIL_BYTES).coerceAtLeast(0)
                val buffer = ByteArray((length - readStart).toInt())
                raf.seek(readStart)
                raf.readFully(buffer)
                var text = String(buffer, Charsets.UTF_8)
                if (readStart > 0) {
                    // 从文件中间切进去，首行大概率是半截 UTF-8 序列，整行丢掉。
                    text = text.substringAfter('\n', "")
                }
                text.lines().takeLast(lineLimit).joinToString("\n").trimEnd()
            }
        }.getOrDefault("")
    }

    fun tailFromLatest(directory: File?, maxLines: Int): String = tail(latestLogFile(directory), maxLines)
}
