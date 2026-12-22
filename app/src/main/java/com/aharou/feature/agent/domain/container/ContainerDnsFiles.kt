package com.aharou.feature.agent.domain.container

import android.content.Context
import android.net.ConnectivityManager
import com.aharou.core.util.FileLogger
import com.aharou.feature.settings.presentation.ContainerDnsMode
import java.io.File

/**
 * 容器 `/etc/resolv.conf` 的写入与「跟随系统」刷新。
 *
 * 从 ContainerInstaller 拆出（该文件已到行数上限）：这里只做 DNS 文件与宿主 IPv4 地址读取，
 * 不涉及安装流程。
 */
internal object ContainerDnsFiles {
    private const val TAG = "ContainerInstaller"
    private val IPV4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private const val MAX_DNS_SERVERS = 3
    /** 自定义档位的标记值，与 [ContainerDnsMode] 日后同名档位的 `.name` 对齐。 */
    private const val CUSTOM_MODE_LABEL = "CUSTOM"
    private val ALI_DNSPOD_DNS = listOf("223.5.5.5", "223.6.6.6", "119.29.29.29")
    private val CLOUDFLARE_GOOGLE_DNS = listOf("1.1.1.1", "1.0.0.1", "8.8.8.8")

    fun serversFor(mode: ContainerDnsMode, context: Context, customRaw: String? = null): List<String> = when (mode) {
        ContainerDnsMode.ALI_DNSPOD -> ALI_DNSPOD_DNS
        ContainerDnsMode.CLOUDFLARE_GOOGLE -> CLOUDFLARE_GOOGLE_DNS
        ContainerDnsMode.SYSTEM -> systemDnsServers(context).ifEmpty { ALI_DNSPOD_DNS }
        ContainerDnsMode.CUSTOM -> customServers(customRaw, ALI_DNSPOD_DNS)
    }

    /**
     * 自定义档位的生效地址：用户填的合法项优先，全非法/空时退回 [fallback]（原有的档位回退）。
     *
     * 设置页与引擎在接入 `CUSTOM` 档时都该走这个函数，别各自 `ContainerDnsCustom.parse` 一遍再决定回退，
     * 否则两边的回退口径会漂。
     */
    fun customServers(raw: String?, fallback: List<String>): List<String> =
        ContainerDnsCustom.effectiveServers(raw, fallback)

    fun write(rootfs: File, servers: List<String>, mode: ContainerDnsMode) {
        if (servers.isEmpty()) return
        writeFile(File(rootfs, "etc/resolv.conf"), servers, mode.name)
    }

    /**
     * 自定义 DNS 的写入。标记写的是字面量 `CUSTOM`，与日后 [ContainerDnsMode] 加同名档位时的 `.name` 一致。
     *
     * 标记必须与 SYSTEM 不同：[refreshSystem] 只认 `aharou-dns-mode: SYSTEM`，换 WiFi / 挂代理后
     * 不会拿宿主 DNS 冲掉用户自己填的地址。
     *
     * 现在 [ContainerDnsMode.CUSTOM] 本身就是这个字面量，[write] 传 CUSTOM 写出来的标记与本方法一致；
     * 保留这个入口是让只写文件的调用方不用依赖枚举。
     *
     * @return 是否写成功（父目录不存在、文件被容器建成只读等都会失败，不抛）。
     */
    fun writeCustom(rootfs: File, servers: List<String>): Boolean {
        if (servers.isEmpty()) return false
        return writeFile(File(rootfs, "etc/resolv.conf"), servers, CUSTOM_MODE_LABEL)
    }

    /**
     * 「跟随系统」模式下把容器 DNS 刷成当前网络的 DNS（换 WiFi / 挂代理后宿主 DNS 会变）。
     * 只在文件里有 `aharou-dns-mode: SYSTEM` 标记时动，否则会冲掉用户选的固定 DNS。
     */
    fun refreshSystem(rootfs: File, context: Context) {
        val conf = File(rootfs, "etc/resolv.conf")
        val text = runCatching { if (conf.isFile) conf.readText() else null }.getOrNull() ?: return
        if (!text.contains("aharou-dns-mode: ${ContainerDnsMode.SYSTEM.name}")) return
        val servers = systemDnsServers(context).ifEmpty {
            if (text.lineSequence().none { it.trim() == "nameserver 172.19.0.2" }) return
            ALI_DNSPOD_DNS
        }
        val current = text.lineSequence().map { it.trim() }.filter { it.startsWith("nameserver ") }.toList()
        if (current == servers.map { "nameserver $it" }) return
        writeFile(conf, servers, ContainerDnsMode.SYSTEM.name)
    }

    private fun writeFile(conf: File, servers: List<String>, modeLabel: String): Boolean {
        return runCatching {
            conf.parentFile?.mkdirs()
            // 容器里常见指向 systemd-resolved 的坏链，先删再写。
            conf.delete()
            conf.writeText(servers.joinToString("") { "nameserver $it\n" } + "# aharou-dns-mode: $modeLabel\n")
            FileLogger.i(TAG, "容器 DNS 已写入：${servers.joinToString()}（$modeLabel）")
            true
        }.onFailure { FileLogger.w(TAG, "写容器 DNS 失败：${it.message}") }.getOrDefault(false)
    }

    /** 宿主当前网络的 IPv4 DNS。只取 IPv4：蜂窝/VPN 常「能配 v6 但出不去」，写进去会先等超时。 */
    private fun systemDnsServers(context: Context): List<String> = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        manager.getLinkProperties(manager.activeNetwork)?.dnsServers
            ?.mapNotNull { it.hostAddress }
            // 内置隧道的虚拟 DNS 只在连接期间有效，不能固化到容器文件。
            ?.filter { IPV4.matches(it) && it != "172.19.0.2" }
            ?.distinct()
            ?.take(MAX_DNS_SERVERS)
            .orEmpty()
    }.getOrElse { emptyList() }
}
