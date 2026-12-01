package com.aharou.feature.git.domain

/** 克隆阶段枚举，顺序与 `git clone --progress` 的实际推进一致。 */
enum class ClonePhase {
    COUNTING,
    COMPRESSING,
    RECEIVING,
    RESOLVING,
    CHECKOUT,
    DONE
}

/**
 * 结构化克隆进度。
 *
 * [percent] 为 null 表示服务端正在计数或压缩，本地尚无字节接收；非 null 为加权后的 0..100 总进度。
 */
data class CloneProgress(
    val percent: Int?,
    val phase: ClonePhase,
    val receivedBytes: Long? = null,
    val speedBytesPerSec: Long? = null,
)

/**
 * 解析 `git clone --progress` 的单行输出。
 *
 * 设计要点：
 * - `remote: Counting/Compressing` 产出 `percent = null` 的阶段状态，让 UI 能明确展示服务端进度而不是一直空白转圈；
 * - 解析 `Receiving objects: 62% (...), 88.53 MiB | 4.21 MiB/s` 中的已接收字节与速率；
 * - PRoot / FUSE 下检出小文件耗时显著高于桌面环境，因此将权重设为：接收 2..68%、解增量 68..82%、检出 82..100%。
 */
internal object CloneProgressParser {

    private val PERCENT_RE = Regex("""(\d{1,3})%""")
    private val BYTES_RE = Regex("""(\d+(?:\.\d+)?)\s*(KiB|MiB|GiB|B|KB|MB|GB)(?!/)""", RegexOption.IGNORE_CASE)
    private val SPEED_RE = Regex("""(\d+(?:\.\d+)?)\s*(KiB|MiB|GiB|B|KB|MB|GB)/s""", RegexOption.IGNORE_CASE)

    fun parse(line: String): CloneProgress? {
        if (line.startsWith("remote:")) {
            return when {
                line.contains("Counting objects") -> CloneProgress(percent = null, phase = ClonePhase.COUNTING)
                line.contains("Compressing objects") -> CloneProgress(percent = null, phase = ClonePhase.COMPRESSING)
                else -> null
            }
        }

        val pct = PERCENT_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)
            ?: return null

        return when {
            line.contains("Receiving objects") -> CloneProgress(
                percent = 2 + pct * 66 / 100,
                phase = ClonePhase.RECEIVING,
                receivedBytes = parseUnitBytes(BYTES_RE.find(line)),
                speedBytesPerSec = parseUnitBytes(SPEED_RE.find(line)),
            )

            line.contains("Resolving deltas") -> CloneProgress(
                percent = 68 + pct * 14 / 100,
                phase = ClonePhase.RESOLVING,
            )

            line.contains("Checking out files") || line.contains("Updating files") -> {
                val weighted = 82 + pct * 18 / 100
                CloneProgress(
                    percent = weighted,
                    phase = if (pct >= 100) ClonePhase.DONE else ClonePhase.CHECKOUT,
                )
            }

            else -> null
        }
    }

    private fun parseUnitBytes(match: MatchResult?): Long? {
        if (match == null) return null
        val value = match.groupValues[1].toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "b" -> 1.0
            "kib" -> 1024.0
            "mib" -> 1024.0 * 1024.0
            "gib" -> 1024.0 * 1024.0 * 1024.0
            "kb" -> 1000.0
            "mb" -> 1000.0 * 1000.0
            "gb" -> 1000.0 * 1000.0 * 1000.0
            else -> return null
        }
        return (value * multiplier).toLong()
    }
}
