package com.aharou.feature.workspace.domain

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.ContainerMount
import com.aharou.feature.agent.domain.container.ContainerMountWriteGuard
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import java.io.File
import java.nio.file.FileSystemLoopException
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 在「容器内路径」与「宿主真实路径」之间互转，让 AI 只看到 / 只使用容器路径。
 *
 * 背景：容器是 PRoot 以当前 profile 的 rootfs 目录为根（`-r rootfs`）跑起来的，
 * 当前工作区目录又被 bind 成容器内的 [CONTAINER_ROOT]（`~/workspace`，展开为 `$HOME/workspace`）。因此「容器内路径」到「宿主真实文件」有两条确定映射：
 * - `~/workspace[/…]` → 宿主工作区目录（写它即写宿主，且容器内可见——bind mount）；
 * - 其它容器绝对路径 `/etc/…`、`/root/…` → 当前 profile rootfs 目录下对应文件（与终端在容器里看到的完全是同一批文件）。
 *
 * 这样文件类工具（read/write/edit）无需进 PRoot 即可读写整个容器文件系统，与 `execute_command` 看到的一致。
 *
 * **profile 感知**：rootfs 目录随当前选中 profile 变化（内置 Alpine 用 filesDir/rootfs，自定义用 filesDir/rootfs_<id>）。
 * 与命令执行共用 [ContainerProfileResolver]，一次解析中始终使用同一工作区和同一镜像。
 *
 * 用本映射器统一：
 * - 工具入参（AI 给的路径）经 [toHostFile] 落到宿主真实文件；
 * - 工具回显/返回的路径经 [toContainerPath] 还原成容器视角（`~/workspace/…` 或 `/etc/…`），对 AI 只暴露容器路径。
 */
@Singleton
class WorkspacePathMapper @Inject constructor(
    private val workspaceRepository: WorkspaceRepository,
    private val containerInstaller: ContainerInstaller,
    private val profileResolver: ContainerProfileResolver,
    private val pathHomeResolver: PathHomeResolver
) {
    /**
     * 跨设备协作期间放开路径越界校验：远端协助者需要读写工作区之外的文件。
     * 由 [com.aharou.feature.remotedevice.RemoteDeviceController] 在开关变化时同步。
     */
    @Volatile
    var allowEscape: Boolean = false
    companion object {
        /** AI 看到的工作区根路径。用 `~` 形式让提示词/工具描述更自然，内部用 [resolvedContainerRoot] 展开后匹配。 */
        const val CONTAINER_ROOT = "~/workspace"
        /** AI 配置目录在容器内的**主**路径（宿主 filesDir/aharou，独立于 rootfs）；旧路径 /root/.aicode 兼容保留。 */
        const val AHAROU_ROOT = "/root/.aharou"
        /** 旧路径（兼容）：与 [AHAROU_ROOT] 指向同一宿主目录。 */
        const val AICODE_ROOT = "/root/.aicode"
        /** 记忆目录（SOUL.md / 核心档案 / 日志）在容器内的路径（宿主 filesDir/aharou-global/memory）。 */
        const val AHAROU_MEMORY_ROOT = "/root/.aharou/memory"
        /** 跨工作区共享区在容器内的路径（宿主 filesDir/shared）：所有工作区共用同一份。 */
        const val SHARED_ROOT = "/root/shared"
        /** 软链解析最大跳数。超过即视为环或病态链接，放弃解析（Linux 内核同量级上限，足够覆盖正常用法）。 */
        private const val MAX_LINK_HOPS = 32
        private const val TAG = "WorkspacePathMapper"
    }

    private class Mapping(val root: File, val rootfs: File, home: String, val mounts: List<ContainerMount>) {
        val wsRoot = "$home/workspace"
        private val reserved = ContainerMountWriteGuard.defaultWritableRoots(home)

        fun mount(path: String): ContainerMount? {
            val match = mounts.firstOrNull {
                it.guestPath == "/" || path == it.guestPath || path.startsWith(it.guestPath + "/")
            } ?: return null
            return match.takeUnless { reserved.any { root ->
                root.length >= match.guestPath.length && (path == root || path.startsWith("$root/"))
            } }
        }
    }

    private fun mapping(workspacePath: String?): Mapping {
        val workspace = workspacePath?.takeIf { it.isNotBlank() } ?: workspaceRepository.currentPath()
        val profile = profileResolver.forWorkspace(workspace)
        val home = pathHomeResolver.home().trimEnd('/')
        val mounts = ContainerMountWriteGuard.mountsOf(profile, home)
            .map { it.copy(guestPath = File(it.guestPath).toPath().normalize().toString()) }
            .distinctBy { it.guestPath }
            .sortedByDescending { it.guestPath.length }
        return Mapping(File(workspace), containerInstaller.rootfsDirFor(profile), home, mounts)
    }

    private fun guestPath(path: String, mapping: Mapping): String {
        val expanded = pathHomeResolver.expandHome(path.trim())
        val absolute = if (expanded.startsWith('/')) expanded else "${mapping.wsRoot}/$expanded"
        return File(absolute).path
    }

    /** AI 配置目录在宿主上的根（容器内 `/root/.aharou` 与旧 `/root/.aicode` 即此目录，独立于 rootfs）。 */
    private fun aicodeRoot(): File = containerInstaller.aharouDir

    /** 记忆目录（SOUL.md 等）在宿主上的根（容器内 `/root/.aharou/memory`）。 */
    private fun aharouMemoryRoot(): File = File(aicodeRoot().parentFile, "aharou-global/memory")

    /** 跨工作区共享区在宿主上的根（容器内 `/root/shared`）。 */
    private fun sharedRoot(): File = containerInstaller.sharedDir

    /**
     * 把 AI 提供的路径解析为宿主真实文件。兼容以下写法：
     * - 容器绝对路径 `~/workspace[/…]`（或展开后的 `$HOME/workspace[/…]`）→ 映射到宿主工作区；
     * - 容器绝对路径 `/root/.aicode[/…]` → 映射到宿主 AI 配置目录（skill / mcp.json，独立于 rootfs）；
     * - 其它容器绝对路径 `/etc/…`、`/root/…` → 映射到 rootfs 内对应文件（容器系统文件）；
     * - 相对路径 `src/Main.kt` → 挂到宿主工作区根下；
     *
     * `/root/.aicode` 必须先于通用 `/`→rootfs 规则匹配，否则会落到 rootfs 内的临时副本（升级即丢）。
     */
    fun toHostFile(path: String, workspacePath: String? = null): File {
        val mapping = mapping(workspacePath)
        return hostFile(guestPath(path, mapping), mapping)
    }

    private fun hostFile(p: String, mapping: Mapping, followFinalLink: Boolean = true): File {
        val root = mapping.root
        val wsRoot = mapping.wsRoot
        mapping.mount(p)?.let { mount ->
            val source = File(mount.hostPath)
            val suffix = p.removePrefix(mount.guestPath).trimStart('/')
            if (suffix.isEmpty()) return source
            val child = File(source, suffix)
            val checked = if (followFinalLink || child.name == ".." || child.name == ".") child else requireNotNull(child.parentFile)
            require(allowEscape || checked.canonicalFile.toPath().startsWith(source.canonicalFile.toPath())) {
                "路径越界，拒绝访问：$p"
            }
            return child
        }
        val file = when {
            p == wsRoot || p == "$wsRoot/" || p == CONTAINER_ROOT || p == "$CONTAINER_ROOT/" -> root
            p.startsWith("$wsRoot/") -> File(root, p.removePrefix("$wsRoot/"))
            p == AHAROU_MEMORY_ROOT || p == "$AHAROU_MEMORY_ROOT/" -> aharouMemoryRoot()
            p.startsWith("$AHAROU_MEMORY_ROOT/") -> File(aharouMemoryRoot(), p.removePrefix("$AHAROU_MEMORY_ROOT/"))
            p == AHAROU_ROOT || p == "$AHAROU_ROOT/" -> aicodeRoot()
            p.startsWith("$AHAROU_ROOT/") -> File(aicodeRoot(), p.removePrefix("$AHAROU_ROOT/"))
            p == AICODE_ROOT || p == "$AICODE_ROOT/" -> aicodeRoot()
            p.startsWith("$AICODE_ROOT/") -> File(aicodeRoot(), p.removePrefix("$AICODE_ROOT/"))
            p == SHARED_ROOT || p == "$SHARED_ROOT/" -> sharedRoot()
            p.startsWith("$SHARED_ROOT/") -> File(sharedRoot(), p.removePrefix("$SHARED_ROOT/"))
            else -> File(mapping.rootfs, p.removePrefix("/"))
        }
        // 防穿越：上面的分支全是字符串前缀匹配，`..` 能逃出各根目录——
        // 例如 `/../../shared_prefs/x.xml` 会落到 App 私有数据区（DataStore / 凭据 / settings）。
        // 所以解析成真实路径后，必须确认它仍落在允许的根之内（工作区 / rootfs / AI 配置 / 记忆）。
        val resolved = runCatching { file.canonicalFile }.getOrElse { file }
        val allowed = listOf(root, mapping.rootfs, aicodeRoot(), aharouMemoryRoot(), sharedRoot())
        if (!allowEscape && allowed.none { resolved.isUnder(it) }) {
            throw IllegalArgumentException("路径越界，拒绝访问：$p")
        }
        return file
    }

    /**
     * 把容器路径解析为宿主文件，并逐段展开路径上的符号链接；[workspacePath] 语义同 [toHostFile]。
     *
     * 为什么需要逐段解析：容器里大量路径本身是软链（`~/workspace`、`/usr/lib/…`、用户自建的链接），
     * `java.io.File` 只认字面路径，本地模式不解析就是「文件明明在，工具却读不到」。
     * 为什么在容器路径空间里逐段走而不是在宿主路径上走：链接目标可能是容器绝对路径
     * （`ln -s /usr/bin x`），必须按容器语义重新映射进 rootfs；当成宿主路径找会落到完全无关的位置。
     *
     * 解析有界：跳数超过 [MAX_LINK_HOPS] 即认定环或病态链接。
     * 坏链接可退回原始映射，越界检查失败不能按未解析的别名继续操作。
     *
     * @param followFinalLink 末级是链接时是否跟随。删除 / 重命名必须传 false：要动的是链接本身。
     */
    fun resolveFile(path: String, workspacePath: String? = null, followFinalLink: Boolean = true): File =
        resolve(path, mapping(workspacePath), followFinalLink)

    internal fun resolveMutationTarget(path: String, workspacePath: String?): File {
        val mapping = mapping(workspacePath)
        val file = resolve(path, mapping, followFinalLink = false)
        // 挂载点是容器目录项，不能把对入口的删除、改名或覆盖转成对手机源目录的操作。
        if (mapping.mounts.isNotEmpty() && file.isDirectory) {
            val target = file.absoluteFile.toPath().normalize()
            if (mapping.mounts.any { File(it.hostPath).absoluteFile.toPath().normalize() == target }) {
                throw java.nio.file.FileSystemException(path, null, "Mount point is busy")
            }
        }
        return file
    }

    private fun resolve(path: String, mapping: Mapping, followFinalLink: Boolean): File {
        val absolute = guestPath(path, mapping)
        val mapped = hostFile(absolute, mapping, followFinalLink)
        return try {
            walkLinks(absolute, mapping, followFinalLink)
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "软链解析失败，按未解析路径处理: $path", e)
            mapped
        }
    }

    /**
     * 在容器路径空间逐段前进：每段映射成宿主文件判断是否为软链，命中就把链接目标插到待处理队列头部
     * （绝对目标回到容器根，相对目标相对链接所在目录）。`..` 在容器根之上饱和，走不出容器。
     */
    private fun walkLinks(path: String, mapping: Mapping, followFinalLink: Boolean): File {
        val pending = ArrayDeque(path.split('/').filter { it.isNotEmpty() })
        var current = ""
        var hops = 0
        while (pending.isNotEmpty()) {
            val part = pending.removeFirst()
            if (part == ".") continue
            if (part == "..") {
                current = current.substringBeforeLast('/', "")
                continue
            }
            val candidate = "$current/$part"
            // 挂载内的软链由宿主处理，但剩余路径仍要走完，才能命中更深的绑定。
            if (mapping.mount(candidate) != null) {
                current = candidate
                continue
            }
            val mapped = hostFile(candidate, mapping)
            // 末级是否跟随由调用方决定：删除 / 重命名要动链接本身，只解析中间段。
            if ((followFinalLink || pending.isNotEmpty()) && Files.isSymbolicLink(mapped.toPath())) {
                if (++hops > MAX_LINK_HOPS) throw FileSystemLoopException(path)
                val target = Files.readSymbolicLink(mapped.toPath()).toString()
                if (target.startsWith("/")) current = ""
                // 先展开链接目标再处理剩余路径，避免提前归一化 `..` 改变链接语义。
                target.split('/').filter { it.isNotEmpty() }.asReversed().forEach { pending.addFirst(it) }
            } else {
                current = candidate
            }
        }
        return hostFile(current.ifEmpty { "/" }, mapping, followFinalLink)
    }

    /**
     * 根目录规范化路径缓存。这几个「根」只在 profile / 工作区切换时变，而 [toHostFile] 每次调用
     * 都要拿它们做越界校验——不缓存的话单次调用要跑 6 次 canonicalize（自身 1 次 + 5 个根各 1 次），
     * 叠加在每次文件读写上都成了可观开销。
     *
     * key 用 [File.getPath]：根变了 key 就变，不会读到过期值；条目数随工作区/profile 数增长，规模有限。
     */
    private val baseCanonicalPaths = ConcurrentHashMap<String, String>()

    private fun File.canonicalPathCached(): String =
        baseCanonicalPaths.getOrPut(path) { runCatching { canonicalPath }.getOrElse { absolutePath } }

    /** [this] 的规范化路径是否位于 [base] 之内（两侧都规范化，避免符号链接导致的误判）。 */
    private fun File.isUnder(base: File): Boolean {
        val basePath = base.canonicalPathCached().trimEnd('/')
        val selfPath = runCatching { canonicalPath }.getOrElse { absolutePath }
        return selfPath == basePath || selfPath.startsWith("$basePath/")
    }

    /**
     * 把宿主路径还原为容器路径：
     * - 位于工作区内 → `~/workspace/…`；
     * - 位于 AI 配置目录内 → `/root/.aicode/…`；
     * - 位于 rootfs 内 → 去掉 rootfs 前缀的容器绝对路径（如 `/etc/apk/repositories`）；
     * - 其余原样返回（极少出现）。
     *
     * 工作区在 `filesDir/projects`、AI 配置在 `filesDir/aicode`、rootfs 在 `filesDir/rootfs`，三者互不重叠，
     * 判断顺序无歧义。
     */
    fun toContainerPath(hostPath: String, workspacePath: String? = null): String {
        val mapping = mapping(workspacePath)
        val rootPath = mapping.root.absolutePath.replace('\\', '/')
        val aicodePath = aicodeRoot().absolutePath.replace('\\', '/')
        val memoryPath = aharouMemoryRoot().absolutePath.replace('\\', '/')
        val sharedPath = sharedRoot().absolutePath.replace('\\', '/')
        val rootfsPath = mapping.rootfs.absolutePath.replace('\\', '/')
        val abs = File(hostPath).absolutePath.replace('\\', '/')
        val raw = hostPath.trim().replace('\\', '/')
        val resolvedWs = mapping.wsRoot.replace('\\', '/')
        return when {
            abs == rootPath -> CONTAINER_ROOT
            abs.startsWith("$rootPath/") -> CONTAINER_ROOT + "/" + abs.removePrefix("$rootPath/")
            // 展开后的 $HOME/workspace 形式也还原为 ~/workspace（bind mount 路径可能以绝对形式出现）
            raw == resolvedWs || abs == resolvedWs -> CONTAINER_ROOT
            raw.startsWith("$resolvedWs/") -> CONTAINER_ROOT + "/" + raw.removePrefix("$resolvedWs/")
            abs.startsWith("$resolvedWs/") -> CONTAINER_ROOT + "/" + abs.removePrefix("$resolvedWs/")
            abs == memoryPath -> AHAROU_MEMORY_ROOT
            abs.startsWith("$memoryPath/") -> AHAROU_MEMORY_ROOT + "/" + abs.removePrefix("$memoryPath/")
            abs == aicodePath -> AHAROU_ROOT
            abs.startsWith("$aicodePath/") -> AHAROU_ROOT + "/" + abs.removePrefix("$aicodePath/")
            abs == sharedPath -> SHARED_ROOT
            abs.startsWith("$sharedPath/") -> SHARED_ROOT + "/" + abs.removePrefix("$sharedPath/")
            abs == rootfsPath -> "/"
            abs.startsWith("$rootfsPath/") -> "/" + abs.removePrefix("$rootfsPath/")
            else -> mountedContainerPath(abs, mapping) ?: hostPath
        }
    }

    /** PRoot 不一定在 rootfs 中创建挂载占位目录。null 表示只有更深层的挂载。 */
    internal fun mountChildren(path: String, workspacePath: String?): Map<String, File?> {
        val mapping = mapping(workspacePath)
        if (mapping.mounts.isEmpty()) return emptyMap()
        val prefix = File(guestPath(path, mapping)).toPath().normalize().toString().trimEnd('/') + "/"
        val result = linkedMapOf<String, File?>()
        for (mount in mapping.mounts) {
            if (!mount.guestPath.startsWith(prefix) || mount.guestPath == prefix || mapping.mount(mount.guestPath) != mount) continue
            val suffix = mount.guestPath.removePrefix(prefix)
            val name = suffix.substringBefore('/')
            if (name == suffix) result[name] = File(mount.hostPath)
            else if (name !in result) result[name] = null
        }
        return result
    }

    /** 宿主 [abs] 落在某额外挂载源下时，还原为容器目标路径；否则 null。 */
    private fun mountedContainerPath(abs: String, mapping: Mapping): String? {
        for ((src, dst) in mapping.mounts.sortedByDescending { it.hostPath.length }) {
            val srcAbs = File(src).absolutePath.trimEnd('/')
            if (abs != srcAbs && !abs.startsWith("$srcAbs/")) continue
            val guest = (dst.trimEnd('/') + abs.removePrefix(srcAbs)).ifEmpty { "/" }
            if (mapping.mount(guest)?.guestPath == dst) return guest
        }
        return null
    }
}
