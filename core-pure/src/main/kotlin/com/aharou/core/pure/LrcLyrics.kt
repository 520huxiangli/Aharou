package com.aharou.core.pure

/**
 * LRC 歌词解析与当前行定位，供内置播放器与歌词弹幕使用。
 *
 * 放在 core-pure 是为了在裸 JVM 上直接验证时间标签、偏移、逐字标签和多时间戳的边界。
 */
data class LyricLine(val timeMs: Long, val text: String)

object LrcLyrics {
    private val timeTag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val offsetTag = Regex("""\[offset:\s*([+-]?\d+)]""", RegexOption.IGNORE_CASE)
    private val wordTag = Regex("""<\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?>""")
    private val metaTag = Regex("""^\[[a-zA-Z#]+:.*]$""")
    private const val UNKNOWN_DURATION_STEP_MS = 3_000L

    /**
     * 解析 LRC；无时间戳的纯文本按 [fallbackDurationMs] 均匀铺开（未知时长时每行间隔 3 秒）。
     * [offset] 为正表示歌词提前显示，因此实际时间要减去它。
     */
    fun parse(raw: String, fallbackDurationMs: Long = 0L): List<LyricLine> {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n').replace("\uFEFF", "")
        if (text.isBlank()) return emptyList()
        val offsetMs = offsetTag.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val timed = mutableListOf<LyricLine>()
        for (line in text.lineSequence()) {
            val times = timeTag.findAll(line).mapNotNull { match ->
                val g = match.groupValues
                val minute = g[1].toLongOrNull() ?: return@mapNotNull null
                val second = g[2].toLongOrNull() ?: return@mapNotNull null
                val fraction = g[3]
                val millis = when (fraction.length) {
                    0 -> 0L
                    1 -> fraction.toLong() * 100
                    2 -> fraction.toLong() * 10
                    else -> fraction.take(3).toLong()
                }
                if (second >= 60) return@mapNotNull null
                minute * 60_000 + second * 1_000 + millis
            }.toList()
            if (times.isEmpty()) continue
            val body = wordTag.replace(timeTag.replace(line, ""), "").trim()
            if (body.isEmpty()) continue
            for (time in times) timed += LyricLine((time - offsetMs).coerceAtLeast(0L), body)
        }
        if (timed.isNotEmpty()) return timed.sortedBy { it.timeMs }

        val plain = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !metaTag.matches(it) }.toList()
        if (plain.isEmpty()) return emptyList()
        val step = if (fallbackDurationMs > 0) (fallbackDurationMs / plain.size).coerceAtLeast(1) else UNKNOWN_DURATION_STEP_MS
        return plain.mapIndexed { index, line -> LyricLine(index * step, line) }
    }

    /** 当前播放位置对应的歌词行下标；早于第一行时返回 -1。 */
    fun activeLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
        var low = 0
        var high = lines.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }
}
