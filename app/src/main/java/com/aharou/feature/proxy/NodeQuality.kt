package com.aharou.feature.proxy

import kotlinx.serialization.Serializable

@Serializable
enum class NodeSort { LATENCY, SPEED, STABILITY, QUALITY }

@Serializable
data class NodeQuality(
    val delays: List<Int> = emptyList(),
    val rates: List<Int> = emptyList(),
    val delayAt: Long = 0,
    val speedAt: Long = 0
) {
    val latency get() = delays.lastOrNull()?.takeIf { it >= 0 }
    val speed get() = rates.lastOrNull()?.takeIf { it > 0 }
    val stability get() = (delays + rates).let { samples ->
        if (samples.isEmpty()) null else 100 * samples.count { it >= 0 } / samples.size
    }
    val degraded get() = (delays.size >= 2 && delays.takeLast(2).all { it < 0 }) ||
        (rates.size >= 2 && rates.takeLast(2).all { it < 300_000 })
    val score: Int get() {
        if (delays.lastOrNull() == -1) return 0
        val timing = latency?.let { 100.0 / (1.0 + it / 300.0) } ?: 40.0
        val bandwidth = if (rates.isEmpty()) 40.0 else rates.takeLast(3).map {
            it.coerceIn(0, 2_000_000) / 20_000.0
        }.average()
        val weight = if (degraded) 0.5 else 1.0
        return ((timing * 0.3 + bandwidth * 0.5 + (stability ?: 0) * 0.2) * weight).toInt()
    }

    fun sample(value: Int, download: Boolean, at: Long): NodeQuality = if (download) {
        copy(rates = (rates + if (value > 0) value else -1).takeLast(5), speedAt = at)
    } else copy(delays = (delays + value.coerceAtLeast(-1)).takeLast(5), delayAt = at)
}

// 仅识别带明确字段前缀的订阅提示，不能因为线路名有“免费”就删掉线路。
private val infoPrefix = Regex("""^(?:[^\p{L}\p{N}]{0,12})(?:剩余流量|剩餘流量|套餐到期(?:时间)?|到期时间|到期時間|流量重置(?:时间)?|traffic left|remaining traffic|expires?)(?:\s*[:：]\s*).+""", RegexOption.IGNORE_CASE)
internal fun isSubscriptionNotice(name: String) = infoPrefix.matches(name.trim())

internal fun ProxyProfile.best(group: String, now: Long): String? {
    val choices = groups.firstOrNull { it.name == group && it.type == "select" }?.choices ?: return null
    return choices.asSequence().filter { it in nodes && !isSubscriptionNotice(it) }
        .filter { name -> quality[name]?.let { q ->
            q.latency != null && now - q.delayAt in 0L..1_800_000L && q.score > 0
        } == true }.maxByOrNull { quality.getValue(it).score }
}

internal fun ProxyProfile.rebalance(now: Long): ProxyProfile {
    val next = selections.toMutableMap()
    for (group in managedGroups) {
        val current = selections[group]?.let(quality::get) ?: continue
        if (!current.degraded) continue
        val candidate = best(group, now) ?: continue
        val q = quality.getValue(candidate)
        if (!q.degraded && q.score > current.score) next[group] = candidate
    }
    return copy(selections = next)
}

internal fun VpnStatus.measured(name: String, value: Int, download: Boolean, at: Long): VpnStatus {
    val q = (quality[name] ?: NodeQuality()).sample(value, download, at)
    val next = copy(quality = quality + (name to q))
    if (download) return next
    return next.copy(
        delays = if (value < 0) delays - name else delays + (name to value),
        failedNodes = if (value < 0) failedNodes + name else failedNodes - name
    )
}
