package com.aharou.feature.settings.data

import android.system.Os
import android.system.OsConstants
import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.core.config.fields.ReadOnlyField
import com.aharou.feature.proxy.NodeSort
import com.aharou.feature.proxy.ProxyController
import com.aharou.feature.proxy.ProxyGroup
import com.aharou.feature.proxy.ProxyProfile
import com.aharou.feature.proxy.ProxyProfileStore
import com.aharou.feature.proxy.ProxyScope
import com.aharou.feature.proxy.ProxyYaml
import com.aharou.feature.proxy.RoutingMode
import com.aharou.feature.proxy.VpnPhase
import com.aharou.feature.proxy.VpnStatus
import com.aharou.feature.proxy.best
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import com.aharou.feature.workspace.domain.model.WorkspaceType
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConfigProxyFields @Inject constructor(
    private val profiles: Lazy<ProxyProfileStore>,
    private val controller: Lazy<ProxyController>,
    private val workspaces: Lazy<WorkspaceRepository>,
    private val executionMode: ExecutionModeHolder,
) : ConfigCollection {
    override val basePath = "network.vpn_profiles"
    override val displayName = "VPN 配置"
    override val description = "add 传 {name,path}（当前本地工作区 ~/workspace/.aharou/attachments/ 下的 YAML 附件）" +
        "或 {name,url}（公网 HTTPS 订阅）；remove 传 id。订阅可设 interval_hours 或写 refresh=true。"
    override val risk = ConfigRisk.SENSITIVE

    private val store get() = profiles.get()
    private val prefs get() = runBlocking(Dispatchers.IO) { store.snapshot() }
    private val vpn get() = controller.get()

    fun registerInto(registry: ConfigRegistry) {
        registry.register(this)
        registry.register(ReadOnlyField(
            "network.vpn_status", "VPN 实际连接状态、选路与延迟（毫秒）", "以 phase 为准，设置与实际连接可能不同。",
            ConfigSchema.Json,
        ) { proxyConfigStatus(vpn.status.value) })
        registry.register(ClosureField(
            "network.vpn_enabled", "VPN 连接请求（读取时仅已连接为 true）", "首次连接请在设置中授权。",
            ConfigSchema.Bool, revertable = false,
            reader = { ConfigValue.Bool(vpn.status.value.phase == VpnPhase.CONNECTED) },
            writer = { value -> proxyOperation {
                if ((value as ConfigValue.Bool).value) {
                    vpn.connect()
                    val status = vpn.status.value
                    if (status.phase == VpnPhase.NEEDS_PERMISSION) error("NEEDS_PERMISSION")
                    if (status.phase == VpnPhase.FAILED) error(status.error ?: "FAILED")
                } else vpn.disconnect()
            } },
        ))
        registry.register(ClosureField(
            "network.vpn_scope", "VPN 代理范围", "app 仅本应用，device 整机。",
            ConfigSchema.StrEnum(listOf("app", "device")),
            reader = { ConfigValue.Str(prefs.scope.name.lowercase()) },
            writer = { value -> proxyOperation { store.setScope(ProxyScope.valueOf(value.text().uppercase())) } },
        ))
        registry.register(ClosureField(
            "network.vpn_mode", "VPN 路由模式", "rule 规则、global 全局、direct 直连。",
            ConfigSchema.StrEnum(listOf("rule", "global", "direct")),
            reader = { ConfigValue.Str(prefs.mode.name.lowercase()) },
            writer = { value -> proxyOperation { store.setMode(RoutingMode.valueOf(value.text().uppercase())) } },
        ))
        registry.register(ClosureField(
            "network.vpn_node_sort", "节点排序", "latency 延迟、speed 吞吐、stability 稳定性、quality 综合质量。",
            ConfigSchema.StrEnum(NodeSort.entries.map { it.name.lowercase() }),
            reader = { ConfigValue.Str(prefs.nodeSort.name.lowercase()) },
            writer = { value -> proxyOperation { store.setSort(NodeSort.valueOf(value.text().uppercase())) } },
        ))
        registry.register(ClosureField(
            "network.vpn_select_best", "选择最佳节点（写 {group}）", "只在已有有效质量数据时切换自动托管组。",
            ConfigSchema.Json, revertable = false,
            reader = { ConfigValue.Obj(emptyMap()) },
            writer = { value ->
                val group = value.objectWith("group").getValue("group").text()
                val active = prefs.active ?: throw ConfigError.InvalidValue("请先选择 VPN 配置")
                val winner = active.best(group, System.currentTimeMillis())
                    ?: throw ConfigError.InvalidValue("该分组没有可用质量数据")
                proxyOperation { store.chooseBest(active, group, winner) }
            },
        ))
        registry.register(ClosureField(
            "network.vpn_active_id", "VPN 当前配置 ID", "写入 network.vpn_profiles 中的配置 ID。",
            ConfigSchema.Str(), revertable = false,
            reader = { ConfigValue.Str(prefs.activeId.orEmpty()) },
            writer = { value -> proxyOperation { store.activate(value.text()) } },
        ))
        registry.register(ClosureField(
            "network.vpn_select", "VPN 选择节点 {group,node}", "使用当前配置 groups 列出的组名和候选名。",
            ConfigSchema.Json, revertable = false,
            reader = { selections(prefs.active?.selections.orEmpty()) },
            writer = { value ->
                val input = value.objectWith("group", "node")
                val active = prefs.active ?: throw ConfigError.InvalidValue("请先选择 VPN 配置")
                val group = active.groups.singleOrNull { proxyLabel(it.name) == input.getValue("group").text() }
                    ?: throw ConfigError.InvalidValue("请从当前配置的 groups 中选择分组")
                val node = group.choices.lookup(input.getValue("node").text())
                proxyOperation { store.select(group.name, node) }
            },
        ))
        registry.register(ClosureField(
            "network.vpn_test_delay", "VPN 测延迟（写节点名，结果见 vpn_status.delays_ms）", "连接后写入节点名。",
            ConfigSchema.Str(), revertable = false,
            reader = { ConfigValue.Str("") },
            writer = { value ->
                val node = prefs.active?.nodes.orEmpty().lookup(value.text())
                proxyOperation { vpn.testDelay(node) }
            },
        ))
        registry.register(ClosureField(
            "network.vpn_test_all", "VPN 测全部节点（写 true）", "连接后逐个测试当前配置的节点。",
            ConfigSchema.Bool, revertable = false,
            reader = { ConfigValue.Bool(false) },
            writer = { value ->
                if (value != ConfigValue.Bool(true)) throw ConfigError.InvalidValue("测全部节点请写 true")
                proxyOperation { vpn.testAllDelays(prefs.active?.nodes.orEmpty()) }
            },
        ))
        registry.register(ClosureField(
            "network.vpn_health_check", "VPN 网络体检（写 true）", "连接后检查站点响应、出口位置、IPv6 和下载速度。",
            ConfigSchema.Bool, revertable = false,
            reader = { ConfigValue.Bool(false) },
            writer = { value ->
                if (value != ConfigValue.Bool(true)) throw ConfigError.InvalidValue("网络体检请写 true")
                proxyOperation { vpn.healthCheck() }
            },
        ))
    }

    override fun childIds() = prefs.profiles.map { it.id }

    override fun fields(forId: String): List<ConfigField> {
        fun profile(): ProxyProfile = prefs.profiles.firstOrNull { it.id == forId }
            ?: throw ConfigError.InvalidValue("VPN 配置不存在")
        val item = prefs.profiles.firstOrNull { it.id == forId } ?: return emptyList()
        val prefix = "$basePath.$forId"
        fun info(key: String, title: String, schema: ConfigSchema, read: (ProxyProfile) -> ConfigValue) =
            ReadOnlyField("$prefix.$key", title, title, schema) { read(profile()) }
        return buildList {
            add(info("name", "配置名称", ConfigSchema.Str()) { ConfigValue.Str(proxyLabel(it.name)) })
            add(info("subscription", "是否订阅", ConfigSchema.Bool) { ConfigValue.Bool(it.subscription) })
            add(info("nodes", "节点", ConfigSchema.Array(ConfigSchema.Str())) { labels(it.nodes) })
            add(info("groups", "分组及可选节点", ConfigSchema.Json) { ConfigValue.Arr(it.groups.map(::groupInfo)) })
            add(info("rule_count", "规则数量", ConfigSchema.Int()) { ConfigValue.Int(it.ruleCount) })
            add(info("selections", "配置中的分组选项", ConfigSchema.Json) { selections(it.selections) })
            if (item.subscription) {
                add(ClosureField(
                    "$prefix.interval_hours", "订阅更新间隔（小时，0 关闭）", "0 关闭，1 至 8760 小时。",
                    ConfigSchema.Int(0, 8760),
                    reader = { ConfigValue.Int(profile().intervalHours) },
                    writer = { value -> proxyOperation { store.setInterval(forId, (value as ConfigValue.Int).value) } },
                ))
                add(ClosureField(
                    "$prefix.refresh", "立即更新订阅（写 true）", "一次性操作，读取时始终为 false。",
                    ConfigSchema.Bool, revertable = false,
                    reader = { ConfigValue.Bool(false) },
                    writer = { value ->
                        if (value != ConfigValue.Bool(true)) throw ConfigError.InvalidValue("更新订阅请写 true")
                        proxyOperation { store.refresh(forId) }
                    },
                ))
            }
        }
    }

    override fun add(payload: ConfigValue): String = add(payload, null)

    internal fun add(payload: ConfigValue, workspace: String?): String {
        val input = proxyImportInput(payload)
        return proxyOperation {
            if (input.url != null) {
                store.subscribe(input.name, input.url)
            } else {
                val repository = workspaces.get()
                require(!workspace.isNullOrBlank() && executionMode.currentMode() != ExecutionMode.REMOTE_SSH)
                require(repository.workspaces.value.any {
                    it.path == workspace && it.available && it.type != WorkspaceType.REMOTE
                } && !repository.usesTree(workspace))
                val attachment = proxyAttachment(File(workspace), requireNotNull(input.path))
                store.importYaml(input.name, readAttachment(attachment))
            }
        }
    }

    override fun remove(id: String) = proxyOperation { store.remove(id) }
}

internal data class ProxyImportInput(val name: String, val path: String?, val url: String?)

internal fun proxyImportInput(payload: ConfigValue): ProxyImportInput {
    val data = payload as? ConfigValue.Obj ?: throw ConfigError.TypeMismatch("{name,path} / {name,url}")
    val source = if ("path" in data.value) "path" else "url"
    val input = data.objectWith("name", source)
    val rawName = input.getValue("name").text()
    val name = rawName.trim()
    if (name.length !in 1..128 || rawName.any { it.isISOControl() }) {
        throw ConfigError.InvalidValue("配置名应为 1 至 128 字，不能含控制字符")
    }
    return ProxyImportInput(name, input["path"]?.text(), input["url"]?.text())
}

private fun ConfigValue.objectWith(vararg keys: String): Map<String, ConfigValue> {
    val obj = (this as? ConfigValue.Obj)?.value
    if (obj == null || obj.keys != keys.toSet()) throw ConfigError.TypeMismatch(keys.joinToString(","))
    return obj
}

private fun ConfigValue.text() = (this as? ConfigValue.Str)?.value?.takeIf { it.isNotBlank() }
    ?: throw ConfigError.TypeMismatch("non-empty string")

internal fun proxyAttachment(workspace: File, path: String): File {
    val relative = path.removePrefix("${WorkspacePathMapper.CONTAINER_ROOT}/").removePrefix("/root/workspace/")
    val directory = ".aharou/attachments/"
    val name = relative.removePrefix(directory)
    require(relative.startsWith(directory) && name.none { it == '/' || it == '\\' || it.isISOControl() })
    require(name.substringAfterLast('.', "").lowercase() in setOf("yaml", "yml"))
    require(workspace.isAbsolute && workspace.isDirectory && !Files.isSymbolicLink(workspace.toPath()))
    val file = File(workspace.canonicalFile, directory + name)
    require(file.canonicalFile == file && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
    return file
}

private fun readAttachment(file: File): ByteArray {
    // 打开后再按文件描述符核对实际目标，避免路径校验与读取之间替换链接。
    val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
    val fd = Os.open(file.path, flags, 0)
    var ownedByStream = false
    try {
        val stat = Os.fstat(fd)
        require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L)
        require(stat.st_size in 1L..ProxyYaml.MAX_BYTES.toLong())
        val expected = Os.lstat(file.path)
        require(file.canonicalFile == file && stat.st_dev == expected.st_dev && stat.st_ino == expected.st_ino)
        val stream = FileInputStream(fd)
        ownedByStream = true
        return stream.use {
            val bytes = ByteArray(stat.st_size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val count = it.read(bytes, offset, bytes.size - offset)
                require(count > 0)
                offset += count
            }
            require(it.read() == -1)
            bytes
        }
    } finally {
        if (!ownedByStream) runCatching { Os.close(fd) }
    }
}

private fun <T> proxyOperation(block: suspend () -> T): T = try {
    runBlocking(Dispatchers.IO) { block() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: ConfigError) {
    throw failure
} catch (failure: Exception) {
    throw ConfigError.IoError(proxyError(failure.message))
}

private fun proxyError(code: String?): String = when (code) {
    "NEEDS_PERMISSION" -> "请到设置的 VPN 代理页面点击连接，在系统弹窗中授权 VPN"
    "FOREGROUND_FAILED" -> "暂时无法启动 VPN，请回到前台，在设置的 VPN 代理页面点击连接"
    "NO_PROFILE" -> "请先导入并选择 VPN 配置"
    "NOT_CONNECTED" -> "请先连接 VPN"
    "DELAY_FAILED" -> "节点延迟测试失败"
    "TUN_FAILED", "CORE_START_FAILED", "CORE_PREPARE_FAILED", "SERVICE_STOPPED" -> "VPN 连接失败，请在设置中检查 VPN 状态"
    "SELECTION_FAILED" -> "VPN 分组选路失败，请核对当前配置"
    else -> "VPN 操作失败，请检查当前配置、订阅或本地工作区 YAML 附件"
}

private val privateLabel = Regex("(?i)://|www\\.|[@=?&]|password|passwd|token|secret|auth|密码|口令|订阅链接|[a-z0-9-]+\\.[a-z]{2,}\\b")

internal fun proxyLabel(text: String): String =
    if (text.startsWith("hidden:") || text.any { it.isISOControl() } || privateLabel.containsMatchIn(text)) {
        "hidden:${java.util.UUID.nameUUIDFromBytes(text.toByteArray())}"
    } else text

private fun List<String>.lookup(label: String): String = singleOrNull { proxyLabel(it) == label }
    ?: throw ConfigError.InvalidValue("请从当前配置中选择节点")

private fun labels(values: List<String>) = ConfigValue.Arr(values.map { ConfigValue.Str(proxyLabel(it)) })

private fun groupInfo(group: ProxyGroup) = ConfigValue.Obj(mapOf(
    "name" to ConfigValue.Str(proxyLabel(group.name)),
    "type" to ConfigValue.Str(proxyLabel(group.type)),
    "choices" to labels(group.choices),
))

private fun selections(values: Map<String, String>) = ConfigValue.Obj(values.entries.associate {
    proxyLabel(it.key) to ConfigValue.Str(proxyLabel(it.value))
})

internal fun proxyConfigStatus(status: VpnStatus): ConfigValue.Obj = ConfigValue.Obj(mapOf(
    "phase" to ConfigValue.Str(status.phase.name.lowercase()),
    "scope" to (status.scope?.let { ConfigValue.Str(it.name.lowercase()) } ?: ConfigValue.Null),
    "profile_id" to (status.profileId?.let { ConfigValue.Str(it) } ?: ConfigValue.Null),
    "mode" to (status.mode?.let { ConfigValue.Str(it.name.lowercase()) } ?: ConfigValue.Null),
    "selected" to selections(status.selected),
    "delays_ms" to ConfigValue.Obj(status.delays.entries.associate { proxyLabel(it.key) to ConfigValue.Int(it.value) }),
    "failed_nodes" to labels(status.failedNodes.toList()),
    "checking" to (status.checking?.let { ConfigValue.Str(proxyLabel(it)) } ?: ConfigValue.Null),
    "completed" to ConfigValue.Int(status.completed),
    "total" to ConfigValue.Int(status.total),
    "waiting_for_network" to ConfigValue.Bool(status.waitingForNetwork),
    "last_switch_at" to (status.lastSwitchAt?.let { ConfigValue.Str(it.toString()) } ?: ConfigValue.Null),
    "warning" to (status.warning?.let { ConfigValue.Str(it) } ?: ConfigValue.Null),
    "errors" to ConfigValue.Arr(status.errors.map { ConfigValue.Obj(mapOf(
        "at" to ConfigValue.Str(it.at.toString()), "code" to ConfigValue.Str(it.code)
    )) }),
    "dns_report" to (status.dnsReport?.let { report -> ConfigValue.Obj(mapOf(
        "resolved" to ConfigValue.Bool(report.resolved), "containers" to ConfigValue.Int(report.containers),
        "with_resolver" to ConfigValue.Int(report.withResolver), "managed_hosts" to ConfigValue.Int(report.managedHosts)
    )) } ?: ConfigValue.Null),
    "health" to (status.health?.let { health -> ConfigValue.Obj(mapOf(
        "dns" to ConfigValue.Bool(health.dns), "ipv4" to ConfigValue.Bool(health.ipv4),
        "ipv6" to ConfigValue.Bool(health.ipv6), "location" to ConfigValue.Str(health.location.orEmpty()),
        "successful" to ConfigValue.Int(health.successful), "total" to ConfigValue.Int(health.responses.size),
        "bytes_per_second" to ConfigValue.Int(health.bytesPerSecond ?: 0)
    )) } ?: ConfigValue.Null),
    "error" to when {
        status.phase == VpnPhase.NEEDS_PERMISSION -> ConfigValue.Str(proxyError("NEEDS_PERMISSION"))
        status.error != null || status.phase == VpnPhase.FAILED -> ConfigValue.Str(proxyError(status.error))
        else -> ConfigValue.Null
    },
))
