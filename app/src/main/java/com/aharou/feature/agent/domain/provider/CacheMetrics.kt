package com.aharou.feature.agent.domain.provider

/** 只有 Anthropic Messages 的 input_tokens 不含读写。无法表示的总量沿用 AIResponse 的未知值 0。 */
internal fun anthropicTotalInputTokens(input: Int, cacheRead: Int?, cacheCreation: Int?): Int {
    val read = cacheRead ?: 0
    val write = cacheCreation ?: 0
    if (input < 0 || read < 0 || write < 0) return 0
    val total = input.toLong() + read + write
    return if (total <= Int.MAX_VALUE) total.toInt() else 0
}

// 消息没有缓存写入列，须在丢弃写入量之前标出矛盾数据；调用记录仍保留供应商原始读写值。
internal fun AIResponse.messageCachedInputTokens(): Int =
    if (consistentCache(inputTokens.toLong(), cachedInputTokens.toLong(), cacheCreationTokens.toLong())) cachedInputTokens else -1

private fun consistentCache(input: Long, read: Long, write: Long): Boolean =
    input >= 0 && read >= 0 && write >= 0 && read <= input - write

/** 输入已是完整总量。读写只是明细，不能依据大小猜测兼容网关是否漏算了其中一项。 */
fun cacheHitRatePercent(
    inputTokens: Long,
    cachedInputTokens: Long,
    cacheCreationTokens: Long = 0L,
): Double? {
    if (inputTokens == 0L || !consistentCache(inputTokens, cachedInputTokens, cacheCreationTokens)) return null
    return cachedInputTokens * 100.0 / inputTokens
}
