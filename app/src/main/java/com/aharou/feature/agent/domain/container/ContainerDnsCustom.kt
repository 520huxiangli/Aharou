package com.aharou.feature.agent.domain.container

/**
 * 用户自定义 DNS 地址的解析与校验（纯函数，不碰 Android / 不解析域名）。
 *
 * 为什么需要它：[ContainerDnsFiles] 原来只有「跟随系统 / 阿里+DNSPod / Cloudflare+Google」三档，
 * 而局域网、Tailscale、私有 VPN 给的解析器常常解析不了公网域名——此时容器里 `apk add` / `pip install`
 * 全部超时，用户唯一能自救的办法就是自己填地址。
 *
 * 只认 IP 字面量：地址会原样拼进容器内的 `resolv.conf` 写入脚本，域名、`@`、`;` 这类东西既不会被
 * musl 当地址用，还可能变成 shell 注入的入口，所以一律按非法值丢掉。**刻意不走 InetAddress**——
 * 那会把字符串当主机名去解析，等于替用户发一次 DNS 查询，断网时还会卡住。
 */
object ContainerDnsCustom {
    /** musl（Alpine）只读前 3 条 nameserver，多写无用，故生效值最多取 3 条。 */
    const val MAX_SERVERS = 3

    /** 解析结果：[servers] 是按输入顺序去重后的合法地址，[invalid] 是被丢掉的原样条目（给界面提示用）。 */
    data class Parsed(val servers: List<String>, val invalid: List<String>) {
        val hasValid: Boolean get() = servers.isNotEmpty()
    }

    /**
     * 按空白、逗号、分号切分（用户可能从别处贴一段 `nameserver 1.1.1.1` 进来，关键词直接丢掉），
     * IPv6 允许写成 `[...]`。非法项记进 [Parsed.invalid]，不抛异常。
     */
    fun parse(raw: String?): Parsed {
        val servers = LinkedHashSet<String>()
        val invalid = mutableListOf<String>()
        for (token in raw.orEmpty().split(Regex("""[\s,;]+"""))) {
            val item = token.trim()
            if (item.isEmpty() || item.equals("nameserver", ignoreCase = true)) continue
            val address = item.removePrefix("[").removeSuffix("]")
            if (isValidAddress(address)) servers += address else invalid += item
        }
        return Parsed(servers.toList(), invalid)
    }

    fun isValidAddress(value: String): Boolean = isIpv4Literal(value) || isIpv6Literal(value)

    /** 点分四段，每段 0-255，不接受前导零（`01` 在部分实现里会被当八进制，含义不唯一）。 */
    fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.length in 1..3 &&
                part.all { it in '0'..'9' } &&
                (part.length == 1 || part[0] != '0') &&
                part.toInt() <= 255
        }
    }

    /**
     * RFC 4291 文本形式：最多一处 `::` 压缩、可选末尾点分四段（`::ffff:192.0.2.1`）、
     * 可选 `%网卡名` 后缀（`fe80::1%wlan0`，resolv.conf 认这个写法）。
     */
    fun isIpv6Literal(value: String): Boolean {
        if (value.isEmpty()) return false
        val percent = value.indexOf('%')
        val address = if (percent >= 0) {
            val zone = value.substring(percent + 1)
            if (zone.isEmpty() || !zone.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }) return false
            value.substring(0, percent)
        } else {
            value
        }
        if (':' !in address) return false
        if (address.count { it == ':' } < 2) return false
        if (":::" in address) return false
        val compressedAt = address.indexOf("::")
        if (compressedAt >= 0 && address.indexOf("::", compressedAt + 2) >= 0) return false

        val head = if (compressedAt >= 0) address.substring(0, compressedAt) else address
        val tail = if (compressedAt >= 0) address.substring(compressedAt + 2) else ""
        val groups = (if (head.isEmpty()) emptyList() else head.split(':')) +
            (if (tail.isEmpty()) emptyList() else tail.split(':'))
        var count = 0
        for ((index, group) in groups.withIndex()) {
            if (group.isEmpty()) return false
            // 末尾那组允许点分四段写法，它顶两个 16 位组。
            if (index == groups.lastIndex && '.' in group) {
                if (!isIpv4Literal(group)) return false
                count += 2
                continue
            }
            if (group.length > 4) return false
            if (!group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
            count += 1
        }
        return if (compressedAt >= 0) count <= 7 else count == 8
    }

    /** 存进配置的形式：一行一个地址；全非法时是空串（不把坏值落盘）。 */
    fun normalize(raw: String?): String = parse(raw).servers.joinToString("\n")

    /**
     * 实际要写进 resolv.conf 的地址：合法项优先；一条都没有时退回 [fallback]（固定档位那组）。
     *
     * 回退是必须的：用户切到自定义档但还没填地址、或填的全是非法值时，写一份没有 nameserver 的
     * resolv.conf 会让容器里所有域名解析直接失败——那比用着别的档位糟糕得多。
     */
    fun effectiveServers(raw: String?, fallback: List<String>): List<String> =
        parse(raw).servers.take(MAX_SERVERS).ifEmpty { fallback.take(MAX_SERVERS) }
}
