package com.aharou.core.pure

/**
 * 多 Key 轮换的纯选择与冷却判定逻辑（无日志/注入/Android 依赖）。
 *
 * 抽在 `core/pure` 以便在裸 JVM 上直接跑平滑加权轮询（SWRR）、冷却过期清理与 Key 脱敏的断言；
 * `ProviderKeyRotator` 保留并发锁与日志副作用，内部选择与冷却计算委托给本文件。
 */

/** 多 Key 轮换的精简候选描述。 */
data class WeightedKeyCandidate(
    val value: String,
    val weight: Int
)

/**
 * 平滑加权轮询（SWRR）：每轮给各候选加上自身 [WeightedKeyCandidate.weight]、取当前权重最大者，
 * 再给选中者减去候选总权重。权重 ≤ 0 的条目不会进入本函数。
 *
 * 状态直接更新在 [weights] 中，调用方在持有锁时调用即可。
 */
fun selectWeightedRoundRobin(
    candidates: List<WeightedKeyCandidate>,
    weights: MutableMap<String, Long>
): String {
    var total = 0L
    var best = candidates.first()
    var bestWeight = Long.MIN_VALUE
    for (candidate in candidates) {
        val next = (weights[candidate.value] ?: 0L) + candidate.weight
        weights[candidate.value] = next
        total += candidate.weight
        if (next > bestWeight) {
            bestWeight = next
            best = candidate
        }
    }
    weights[best.value] = (weights[best.value] ?: 0L) - total
    return best.value
}

/**
 * 判定 [stateKey] 在 [nowMillis] 时刻是否仍处于冷却中；
 * 若已过期会顺带从 [cooldownUntil] 移除并返回 false。
 */
fun isKeyCoolingDown(
    cooldownUntil: MutableMap<String, Long>,
    stateKey: String,
    nowMillis: Long
): Boolean {
    val until = cooldownUntil[stateKey] ?: return false
    if (nowMillis >= until) {
        cooldownUntil.remove(stateKey)
        return false
    }
    return true
}

/** 日志脱敏：只留末 4 位，避免把完整 Key 写进日志文件。 */
fun maskSecretKeyTail(key: String): String =
    if (key.length <= 4) "****" else "****${key.takeLast(4)}"
