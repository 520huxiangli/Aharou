package com.aharou.feature.proxy

import kotlinx.serialization.Serializable

@Serializable
enum class ProxyScope { APP, DEVICE }

@Serializable
enum class RoutingMode { RULE, GLOBAL, DIRECT }
enum class VpnPhase { OFF, NEEDS_PERMISSION, CONNECTING, CONNECTED, FAILED }

@Serializable
data class ProxyGroup(val name: String, val type: String, val choices: List<String>)

@Serializable
data class ProxyProfile(
    val id: String,
    val name: String,
    val subscription: Boolean,
    val intervalHours: Int = 0,
    val nodes: List<String> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val ruleCount: Int = 0,
    val selections: Map<String, String> = emptyMap(),
    val revision: Long = 0L,
    val notices: List<String> = emptyList(),
    val managedGroups: Set<String> = emptySet(),
    val quality: Map<String, NodeQuality> = emptyMap()
)

@Serializable
data class ProxyPreferences(
    val profiles: List<ProxyProfile> = emptyList(),
    val activeId: String? = null,
    val scope: ProxyScope = ProxyScope.APP,
    val mode: RoutingMode = RoutingMode.RULE,
    val nodeSort: NodeSort = NodeSort.LATENCY
) {
    val active: ProxyProfile? get() = profiles.firstOrNull { it.id == activeId }
}

data class VpnStatus(
    val phase: VpnPhase = VpnPhase.OFF,
    val scope: ProxyScope? = null,
    val profileId: String? = null,
    val mode: RoutingMode? = null,
    val error: String? = null,
    val delays: Map<String, Int> = emptyMap(),
    val selected: Map<String, String> = emptyMap(),
    val failedNodes: Set<String> = emptySet(),
    val checking: String? = null,
    val completed: Int = 0,
    val total: Int = 0,
    val lastSwitchAt: Long? = null,
    val errors: List<ProxyIssue> = emptyList(),
    val failedChecks: List<String> = emptyList(),
    val ruleTarget: String? = null,
    val health: ProxyHealth? = null,
    val waitingForNetwork: Boolean = false,
    val warning: String? = null,
    val probe: String? = null,
    val quality: Map<String, NodeQuality> = emptyMap(),
    val dnsReport: DnsReport? = null,
    val revision: Long? = null
) {
    val route: String? get() {
        if (phase != VpnPhase.CONNECTED) return null
        var current = when (mode) {
            RoutingMode.GLOBAL -> "GLOBAL"
            RoutingMode.DIRECT -> "DIRECT"
            RoutingMode.RULE -> ruleTarget ?: return null
            null -> return null
        }
        val seen = mutableSetOf<String>()
        while (seen.add(current)) current = selected[current] ?: return current
        return null
    }
}

data class ProxyIssue(val at: Long, val code: String)

data class DnsReport(
    val at: Long,
    val hosts: Map<String, DnsComparison>,
    val containers: Int,
    val withResolver: Int,
    val managedHosts: Int
) {
    val resolved get() = hosts.isNotEmpty() && hosts.values.all { it.system > 0 && it.core > 0 && !it.blocked }
}

data class DnsComparison(val system: Int, val core: Int, val overlap: Boolean, val blocked: Boolean) {
    val result get() = when {
        blocked -> "NON_PUBLIC"
        system == 0 || core == 0 -> "NO_ANSWER"
        !overlap -> "DIFFERENT"
        else -> "OVERLAP"
    }
}

data class ProxyHealth(
    val at: Long,
    val dns: Boolean,
    val ipv4: Boolean,
    val ipv6: Boolean,
    val location: String?,
    val responses: Map<String, Int>,
    val bytesPerSecond: Int?,
    val elapsedMs: Map<String, Int> = emptyMap(),
    val failures: Map<String, String> = emptyMap()
) {
    val successful get() = responses.count { (site, code) -> code in 200..299 && site !in failures }
}

internal fun VpnStatus.record(code: String?, now: Long = System.currentTimeMillis()): VpnStatus =
    if (code.isNullOrEmpty()) this else copy(errors = (listOf(ProxyIssue(now, code)) + errors).take(5))

internal fun orderedChoices(group: ProxyGroup, status: VpnStatus?, sort: NodeSort = NodeSort.LATENCY): List<String> {
    if (status == null) return group.choices
    return group.choices.sortedWith(compareBy<String> { it in status.failedNodes }.thenByDescending { name ->
        val q = status.quality[name]
        when (sort) {
            NodeSort.LATENCY -> status.delays[name]?.let { -it }
            NodeSort.SPEED -> q?.speed
            NodeSort.STABILITY -> q?.stability
            NodeSort.QUALITY -> q?.score
        }
    })
}
