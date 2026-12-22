package com.aharou.feature.proxy

import com.aharou.core.net.UrlSafetyPolicy
import java.net.InetAddress
import java.net.IDN
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.events.DocumentEndEvent
import org.yaml.snakeyaml.events.DocumentStartEvent
import org.yaml.snakeyaml.events.Event
import org.yaml.snakeyaml.events.MappingEndEvent
import org.yaml.snakeyaml.events.MappingStartEvent
import org.yaml.snakeyaml.events.ScalarEvent
import org.yaml.snakeyaml.events.SequenceEndEvent
import org.yaml.snakeyaml.events.SequenceStartEvent
import org.yaml.snakeyaml.events.StreamEndEvent
import org.yaml.snakeyaml.events.StreamStartEvent
import org.yaml.snakeyaml.representer.Representer

internal object ProxyYaml {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val PROBE = "https://www.gstatic.com/generate_204"
    private val builtins = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "PASS-RULE", "COMPATIBLE", "GLOBAL")
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val dns = listOf("https://223.5.5.5/dns-query", "https://1.1.1.1/dns-query")

    class Config(
        private val proxies: List<Map<String, Any>>,
        private val groupMaps: List<Map<String, Any>>,
        private val rules: List<String>,
        val groups: List<ProxyGroup>,
        val notices: List<String>
    ) {
        val nodes = proxies.map { it.getValue("name") as String }
        val ruleCount get() = rules.size
        val ruleTarget get() = rules.firstOrNull { it.substringBefore(',').trim() == "MATCH" }
            ?.substringAfter(',')?.trim()

        fun selections(previous: Map<String, String>): Map<String, String> = buildMap {
            val automaticGroups = groups.filter { it.type == "url-test" }.mapTo(hashSetOf()) { it.name }
            groups.filter { it.type == "select" }.forEach { group ->
                val old = previous[group.name]
                if (old != null && old in group.choices) put(group.name, old)
                else {
                    val automatic = group.choices.firstOrNull { it in automaticGroups }
                    if (automatic != null) put(group.name, automatic)
                    else if (group.name == "GLOBAL") {
                        put(group.name, groups.firstOrNull { it.type == "fallback" }?.name ?: nodes.first())
                    }
                }
            }
        }

        fun render(mode: RoutingMode, selected: Map<String, String>, ipv6Dns: Boolean = true): ByteArray {
            val ordered = groupMaps.mapIndexed { i, map ->
                val group = groups[i]
                val choice = selected[group.name]
                if (group.type == "select" && choice != null && choice in group.choices) {
                    map + ("proxies" to (listOf(choice) + (group.choices - choice)))
                } else map
            }
            val runtime = linkedMapOf(
                "mode" to mode.name.lowercase(),
                "allow-lan" to false,
                "log-level" to "silent",
                "ipv6" to true,
                "profile" to mapOf("store-selected" to false, "store-fake-ip" to false),
                "dns" to linkedMapOf(
                    "enable" to true, "enhanced-mode" to "redir-host", "ipv6" to ipv6Dns,
                    "use-system-hosts" to false, "use-hosts" to false,
                    "default-nameserver" to listOf("223.5.5.5", "1.1.1.1"),
                    "nameserver" to dns, "proxy-server-nameserver" to dns.toMutableList()
                ),
                "proxies" to proxies,
                "proxy-groups" to ordered,
                "rules" to rules
            )
            val options = DumperOptions().apply {
                defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
                splitLines = false
            }
            return Yaml(options).dump(runtime).toByteArray()
        }
    }

    fun parse(bytes: ByteArray): Config = try {
        require(bytes.size in 1..MAX_BYTES)
        val root = Reader(bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")).root()
        val names = mutableSetOf<String>()
        val entries = (root["proxies"] as List<*>).map { it as Map<*, *> }
        val notices = entries.map { it.string("name") }.filter(::isSubscriptionNotice).distinct()
        val excluded = notices.toMutableSet()
        val proxies = entries.filterNot { it.string("name") in excluded }.map { node(it, names) }
        require(proxies.isNotEmpty())
        val groups = mutableListOf<ProxyGroup>()
        val sourceGroups = root.list("proxy-groups").map { it as Map<*, *> }
        // 从只剩说明项的分组向上移除空引用，不把空代理组退化成直连。
        val parents = mutableMapOf<String, MutableList<String>>()
        val remaining = sourceGroups.associate { group ->
            val name = group.string("name")
            require(name !in excluded)
            val members = group.list("proxies")
            require(members.isNotEmpty())
            members.forEach { member -> parents.getOrPut(member as String) { mutableListOf() }.add(name) }
            name to members.size
        }.toMutableMap()
        require(remaining.size == sourceGroups.size)
        val removed = ArrayDeque(notices)
        while (removed.isNotEmpty()) {
            for (parent in parents[removed.removeFirst()].orEmpty()) {
                val count = remaining.getValue(parent) - 1
                remaining[parent] = count
                if (count == 0 && excluded.add(parent)) removed.addLast(parent)
            }
        }
        val maps = sourceGroups.filterNot { it.string("name") in excluded }.map { raw ->
            val name = raw.uniqueName(names)
            val type = raw.string("type")
            require(type in setOf("select", "url-test", "fallback"))
            val choices = raw.list("proxies").map { it as String }.filterNot { it in excluded }
            require(choices.isNotEmpty() && choices.distinct().size == choices.size)
            groups.add(ProxyGroup(name, type, choices))
            buildMap<String, Any> {
                put("name", name)
                put("type", type)
                put("proxies", choices)
                if (type != "select") {
                    // 导入文件不能指定后台周期访问的地址。
                    put("url", PROBE)
                    put("interval", raw.int("interval", 1..Int.MAX_VALUE) ?: 300)
                    raw.int("tolerance", 0..65535)?.let { put("tolerance", it) }
                    raw.bool("lazy")?.let { put("lazy", it) }
                }
            }
        }
        groups.forEach { group ->
            require(group.choices.all { it in names || (it in builtins && it != "GLOBAL") })
        }
        checkNoCycles(groups)
        val rules = root.list("rules").map { item ->
            val rule = item as String
            val fields = rule.split(',', limit = 5).map { it.trim() }
            val target = when (fields.first()) {
                "MATCH" -> 1
                "DOMAIN", "DOMAIN-KEYWORD", "DOMAIN-SUFFIX", "DOMAIN-REGEX", "DOMAIN-WILDCARD",
                "IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR", "GEOIP", "DST-PORT", "SRC-PORT",
                "PROCESS-NAME", "PROCESS-NAME-REGEX", "NETWORK" -> 2
                else -> error("rule")
            }
            require(fields.size == target + 1 || (target == 2 && fields.size == 4 && fields.last() == "no-resolve"))
            require(fields[1].isNotBlank() && rule.none(Char::isISOControl))
            require(fields[target] in names || fields[target] in builtins)
            if (fields.first() == "GEOIP") require(fields[1].matches(Regex("[a-zA-Z]{2}|(?i:lan|private)")))
            rule
        }
        groups.add(ProxyGroup("GLOBAL", "select", listOf("DIRECT", "REJECT") + names))
        Config(proxies, maps, rules, groups, notices)
    } catch (_: Exception) {
        throw IllegalArgumentException("PROXY_YAML_INVALID")
    }

    private fun checkNoCycles(groups: List<ProxyGroup>) {
        val incoming = groups.associate { it.name to 0 }.toMutableMap()
        val byName = groups.associateBy { it.name }
        for (group in groups) for (choice in group.choices) {
            if (choice in incoming) incoming[choice] = incoming.getValue(choice) + 1
        }
        val queue = ArrayDeque(incoming.filterValues { it == 0 }.keys)
        var processed = 0
        while (queue.isNotEmpty()) {
            val group = byName.getValue(queue.removeFirst())
            processed++
            for (choice in group.choices) {
                val count = incoming[choice] ?: continue
                incoming[choice] = count - 1
                if (count == 1) queue.addLast(choice)
            }
        }
        require(processed == groups.size)
    }

    private fun node(raw: Map<*, *>, names: MutableSet<String>): Map<String, Any> = buildMap {
        put("name", raw.uniqueName(names))
        val type = raw.string("type")
        require(type in setOf("anytls", "ss", "trojan", "http", "socks5", "vmess", "vless", "hysteria2"))
        put("type", type)
        put("server", publicHost(raw.string("server")))
        put("port", requireNotNull(raw.int("port", 1..65535)))
        if (type in setOf("anytls", "ss", "trojan", "hysteria2")) require(raw.string("password").isNotEmpty())
        if (type == "vmess" || type == "vless") require(raw.string("uuid").isNotBlank())
        if (type == "vmess" || type == "ss") require(raw.string("cipher").isNotBlank())
        if (type == "vmess") {
            require(raw.string("cipher").lowercase() in setOf("auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero"))
            require(raw.int("alterId", 0..65535) != null)
        }
        if (type == "hysteria2" && "obfs" in raw && raw.string("obfs").isNotEmpty()) {
            require(raw.string("obfs") in setOf("salamander", "gecko") && raw.string("obfs-password").isNotEmpty())
        }
        if ("fingerprint" in raw && raw.string("fingerprint").isNotEmpty()) {
            require(raw.string("fingerprint").replace(":", "").trim().matches(Regex("[0-9a-fA-F]{64}")))
        }
        require(!raw.containsKey("plugin") && !raw.containsKey("reality-opts"))
        if (raw.containsKey("network")) require(raw.string("network") == "tcp")
        for (key in listOf("password", "username", "sni", "servername", "client-fingerprint", "fingerprint",
            "uuid", "cipher", "flow", "ip-version", "packet-encoding", "obfs", "obfs-password")) {
            if (key in raw) put(key, raw.string(key))
        }
        for (key in listOf("udp", "tls", "skip-cert-verify", "tfo", "mptcp", "xudp")) {
            raw.bool(key)?.let { put(key, it) }
        }
        for (key in listOf("idle-session-check-interval", "idle-session-timeout", "min-idle-session", "alterId")) {
            raw.int(key, 0..65535)?.let { put(key, it) }
        }
        if ("alpn" in raw) put("alpn", raw.list("alpn").map { it as String })
    }

    fun subscriptionUrl(value: String): HttpUrl = try {
        value.trim().toHttpUrl().also {
            require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null)
            publicHost(it.host)
        }
    } catch (_: Exception) {
        throw IllegalArgumentException("PROXY_URL_INVALID")
    }

    private fun publicHost(input: String): String {
        val host = input.removeSurrounding("[", "]").removeSuffix(".").lowercase()
        if (':' in host || host.all { it.isDigit() || it == '.' }) {
            if (':' in host) require(host.all { it in "0123456789abcdef:." })
            else require(host.split('.').let { parts ->
                parts.size == 4 && parts.all { part ->
                    val n = part.toIntOrNull()
                    n != null && n in 0..255 && n.toString() == part
                }
            })
            val address = InetAddress.getByName(host)
            require(!UrlSafetyPolicy.isBlockedAddress(address))
            require(address.address.size != 16 || (address.address[0].toInt() and 0xfe) != 0xfc)
            return host
        }
        val domain = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase()
        require(domain.length <= 253 && '.' in domain && domain.split('.').all { label.matches(it) })
        require(domain.substringAfterLast('.').any { it in 'a'..'z' })
        require(!domain.endsWith(".localhost") && !domain.endsWith(".local") && !domain.endsWith(".internal"))
        return domain
    }

    private fun Map<*, *>.uniqueName(names: MutableSet<String>) = string("name").also { name ->
        require(name.isNotBlank() && name == name.trim() && name.none(Char::isISOControl))
        require(name !in builtins && names.add(name))
    }

    private fun Map<*, *>.string(key: String) = get(key) as String
    private fun Map<*, *>.list(key: String) = if (containsKey(key)) get(key) as List<*> else emptyList<Any>()
    private fun Map<*, *>.bool(key: String) = get(key)?.let { (it as String).lowercase().toBooleanStrict() }
    private fun Map<*, *>.int(key: String, range: IntRange) = get(key)?.let {
        (it as String).toInt().also { n -> require(n in range) }
    }

    // 只消费 SnakeYAML 事件，不解析对象标签、合并或别名，避免 YAML 1.1 把原始口令当成日期、八进制或布尔值。
    private class Reader(text: String) {
        private val options = LoaderOptions().apply {
            codePointLimit = MAX_BYTES
            nestingDepthLimit = 32
            maxAliasesForCollections = 0
            isAllowDuplicateKeys = false
        }
        private val output = DumperOptions()
        private val events = Yaml(
            SafeConstructor(options), Representer(output), output, options
        ).parse(text.reader()).iterator()
        private var count = 0

        fun root(): Map<*, *> {
            require(events.next() is StreamStartEvent && events.next() is DocumentStartEvent)
            val root = value(events.next(), 0) as Map<*, *>
            require(events.next() is DocumentEndEvent && events.next() is StreamEndEvent)
            return root
        }

        private fun scalar(event: Event): String {
            require(event is ScalarEvent && event.anchor == null && event.tag == null)
            return event.value
        }

        private fun value(event: Event, depth: Int): Any {
            require(depth <= 32 && ++count <= 150_000)
            return when (event) {
                is ScalarEvent -> scalar(event)
                is MappingStartEvent -> {
                    require(event.anchor == null && event.tag == null)
                    val result = linkedMapOf<String, Any>()
                    while (true) {
                        val key = events.next()
                        if (key is MappingEndEvent) break
                        val name = scalar(key)
                        require(name != "<<" && name !in result)
                        result[name] = value(events.next(), depth + 1)
                    }
                    result
                }
                is SequenceStartEvent -> {
                    require(event.anchor == null && event.tag == null)
                    val result = mutableListOf<Any>()
                    while (true) {
                        val item = events.next()
                        if (item is SequenceEndEvent) break
                        result.add(value(item, depth + 1))
                    }
                    result
                }
                else -> error("yaml")
            }
        }
    }
}
