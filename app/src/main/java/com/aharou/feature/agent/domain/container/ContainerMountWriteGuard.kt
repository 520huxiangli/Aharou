package com.aharou.feature.agent.domain.container

/**
 * 一条解析后的额外挂载：宿主源 + 容器目标 + 是否只读。
 *
 * 只读只对**文件工具**生效（proot 的 `-b` 不支持只读挂载），容器内 shell 仍按可写看待。
 */
data class ContainerMount(
    val hostPath: String,
    val guestPath: String,
    val readOnly: Boolean
)

/** 写入被只读挂载拦下的说明；[message] 直接作为工具错误文本返回，必须说清是哪条挂载。 */
class ReadOnlyMountDenial(
    val guestPath: String,
    val mount: ContainerMount
) {
    val message: String =
        "$guestPath 位于只读挂载 ${mount.guestPath}（宿主 ${mount.hostPath}）内，文件工具拒绝写入。" +
            "这条挂载在容器配置里被标了只读；要写入就取消只读，" +
            "或用容器内命令写（只读标记目前只约束文件工具，不拦 shell）。"
}

/**
 * 判断一个容器内路径是否落在只读挂载里，给写文件类工具在动磁盘前挡一道。
 *
 * 只在**明确命中只读挂载**时拒绝，其余一律放行（宁可漏挡，不要误伤正常写）：
 *  - 路径落在工作区 / AI 配置 / 共享区，且这些可写根不比命中的挂载浅 → 放行。引擎自己把工作区挂成可写，
 *    只读标记只用来收外部挂载，不该反过来把工作区锁死；
 *  - 同一个容器目标既有可写声明又有只读声明属于配置自相矛盾 → 放行；
 *  - 相对路径（按文件工具语义落在工作区）、非法绑定、空路径 → 放行。
 *
 * 纯字符串运算，不碰文件系统：判定依据是配置，而配置在 proot 启动后不会再变；
 * 也不解析符号链接——挂载点内的软链指向哪儿由容器内决定，那种情况判不准，按放行处理。
 */
object ContainerMountWriteGuard {
    /** 容器内 HOME 的默认值；实际值随设置变（见 PathHomeResolver），由调用方传入。 */
    const val DEFAULT_HOME = "/root"

    /**
     * 引擎固定挂成可写的容器目录：工作区 + AI 配置 + 记忆 + 共享区。
     *
     * 这几个字面量与 [com.aharou.feature.workspace.domain.WorkspacePathMapper] 的常量同源；不复用那边的常量是为了
     * 不让 container 域反向依赖 workspace 域。工作区根随 HOME 变，所以由 [defaultWritableRoots] 拼出来。
     */
    fun defaultWritableRoots(home: String = DEFAULT_HOME): List<String> = listOf(
        home.trimEnd('/').ifEmpty { "" } + "/workspace",
        "/root/.aharou",
        "/root/.aicode",
        "/root/.aharou/memory",
        "/root/shared"
    )

    /** 当前 profile 的挂载表；null（未解析到 profile）时为空，即不拦任何写入。 */
    fun mountsOf(profile: ContainerProfile?, home: String = DEFAULT_HOME): List<ContainerMount> =
        profile?.let { parseMounts(it.extraBindings, it.readOnlyBindings, home) }.orEmpty()

    /** [denialFor] 的便捷版：自己从 profile 取挂载表与可写根（两者的 HOME 用同一个）。 */
    fun denialForPath(
        path: String,
        profile: ContainerProfile?,
        home: String = DEFAULT_HOME
    ): ReadOnlyMountDenial? = denialFor(path, mountsOf(profile, home), defaultWritableRoots(home), home)

    /**
     * 解析绑定字符串（`宿主:容器`）并套上只读标记。
     *
     * 非法绑定直接跳过：引擎本来就不会把它拼进 argv（见 LinuxContainerEngine.buildBaseProotArgv），
     * 这里也一样，否则配置里留一条坏项就能拦掉对别的挂载的写入。
     */
    fun parseMounts(
        bindings: List<String>,
        readOnlyBindings: List<String>,
        home: String = DEFAULT_HOME
    ): List<ContainerMount> {
        val readOnly = readOnlyBindings.toSet()
        val seen = LinkedHashSet<String>()
        return bindings.mapNotNull { raw ->
            val binding = raw.trim()
            if (binding.isEmpty() || !seen.add(binding)) return@mapNotNull null
            if (ContainerProfile.validateBinding(binding) != null) return@mapNotNull null
            val idx = binding.indexOf(':')
            val host = binding.substring(0, idx).trim()
            val guest = expandHome(binding.substring(idx + 1).trim(), home).trimEnd('/').ifEmpty { "/" }
            ContainerMount(host, guest, binding in readOnly)
        }
    }

    /**
     * [path] 落在只读挂载里时返回拒绝说明，否则 null（允许写）。
     *
     * [path] 是工具入参原样（可以是 `~/workspace/x`、`/mnt/sd/x` 或相对路径），[writableRoots] 见
     * [defaultWritableRoots]——调用方传了别的 HOME 时要把对应的工作区根一起换掉。
     */
    fun denialFor(
        path: String,
        mounts: List<ContainerMount>,
        writableRoots: List<String> = defaultWritableRoots(),
        home: String = DEFAULT_HOME
    ): ReadOnlyMountDenial? {
        if (mounts.isEmpty()) return null
        val target = normalizeGuestPath(path, home) ?: return null
        val hits = mounts.filter { isUnder(target, it.guestPath) }
        if (hits.isEmpty()) return null
        val deepest = hits.maxOf { it.guestPath.length }
        val mostSpecific = hits.filter { it.guestPath.length == deepest }
        if (mostSpecific.none { it.readOnly }) return null
        // 可写根不比命中的挂载浅 = 路径同时就在可写区里；同深也算（工作区自己被挂成只读是配置自相矛盾，
        // 按「不误伤」放行）。更深说明只读挂载开在可写区里面，那是用户明确想要的效果，照旧拒绝。
        if (writableRoots.any { root ->
                val normalizedRoot = root.trimEnd('/')
                isUnder(target, normalizedRoot.ifEmpty { "/" }) && normalizedRoot.length >= deepest
            }
        ) {
            return null
        }
        return ReadOnlyMountDenial(target, mostSpecific.first { it.readOnly })
    }

    /**
     * 把工具入参规范成容器内绝对路径；判不了（空、含 NUL、相对路径）时返回 null，调用方按放行处理。
     *
     * `..` 按词法消掉：挂载边界在没有符号链接介入时就按词法生效，`/mnt/ro/../x` 确实不在 `/mnt/ro` 里。
     */
    fun normalizeGuestPath(path: String, home: String = DEFAULT_HOME): String? {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return null
        val expanded = expandHome(trimmed, home)
        if (!expanded.startsWith("/")) return null
        val segments = ArrayDeque<String>()
        for (segment in expanded.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeLast()
                else -> segments.addLast(segment)
            }
        }
        return "/" + segments.joinToString("/")
    }

    private fun isUnder(path: String, root: String): Boolean {
        root.trimEnd('/').let { base ->
            if (base.isEmpty()) return true   // 根挂载（`宿主:/`）覆盖一切
            return path == base || path.startsWith("$base/")
        }
    }

    private fun expandHome(path: String, home: String): String {
        val h = home.trimEnd('/').ifEmpty { "/" }
        return when {
            path == "~" -> h
            path.startsWith("~/") -> h + path.removePrefix("~")
            else -> path
        }
    }
}
