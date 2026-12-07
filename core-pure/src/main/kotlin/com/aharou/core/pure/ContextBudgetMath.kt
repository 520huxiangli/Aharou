package com.aharou.core.pure

/**
 * 上下文 Token 估算与工具证据截断的纯计算逻辑。
 *
 * 放在 `core/pure` 以便在裸 JVM 上直接验证 token 校准、安全余量计算与头尾保留截断逻辑，
 * 供 `ModelContextPolicy`、`ContextTokenEstimator` 与 `EvidenceLedger` 委托复用。
 */

/** 无校准基线时给压缩触发用的放大比例（110%）。 */
private const val UNCALIBRATED_COMPACTION_SAFETY_PERCENT = 110L
private const val CHARS_PER_TOKEN_ESTIMATE = 4

/** 字符数折算 token 数的向上取整估算。 */
fun estimateTokensFromChars(chars: Int): Int =
    chars / CHARS_PER_TOKEN_ESTIMATE + if (chars % CHARS_PER_TOKEN_ESTIMATE == 0) 0 else 1

/** 按 ASCII（每 4 字符 1 token）与非 ASCII（每字符 1 token）分别估算文本 token 数。 */
fun estimateTextTokensPure(text: String): Int {
    var ascii = 0
    var other = 0
    text.forEach { if (it.code < 128) ascii++ else other++ }
    return estimateTokensFromChars(ascii) + other
}

/**
 * 有上游实测用量 [baselineUsage] 时以它为锚点，只把锚点之后新增内容的估算增量叠上去；
 * 无基线时退回原始估算 [estimated]。
 */
fun calibrateEstimatedTokens(estimated: Int, baselineEstimate: Int, baselineUsage: Int): Int =
    if (baselineUsage > 0) {
        (baselineUsage.toLong() + (estimated.toLong() - baselineEstimate).coerceAtLeast(0))
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    } else {
        estimated
    }

/**
 * 「要不要压缩」专用的保守值：有实测基线时走 [calibrateEstimatedTokens]，
 * 无基线时按 110% 留余量。
 */
fun compactionTriggerTokens(estimated: Int, baselineEstimate: Int, baselineUsage: Int): Int =
    if (baselineUsage > 0) {
        calibrateEstimatedTokens(estimated, baselineEstimate, baselineUsage)
    } else {
        (estimated.toLong() * UNCALIBRATED_COMPACTION_SAFETY_PERCENT / 100)
            .coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

/**
 * 把过长的工具结果压成保留头尾的关键片段；不超过 [maxChars] 时原样返回。
 * 保留开头 [headChars] 与结尾 [tailChars]，中间用 `" … "` 连接。
 */
fun truncateEvidenceExcerpt(
    text: String,
    maxChars: Int = 500,
    headChars: Int = 300,
    tailChars: Int = 180
): String {
    if (text.length <= maxChars) return text
    return text.take(headChars) + " … " + text.takeLast(tailChars)
}
