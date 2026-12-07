package com.aharou.feature.browser

import android.content.Context
import java.io.File

/**
 * 沙箱路径解析（Aharou 容器版）。
 *
 * 把容器内逻辑路径映射到宿主文件系统的物理路径，供浏览器 `aharou://` / `minis://` URL 拦截与
 * 文件浏览器正确展示容器目录内容。
 *
 * 挂载关系（与 `WorkspacePathMapper` / `ContainerInstaller` 对齐）：
 * - `/root/workspace` → 当前会话或当前工作区目录（回退 `filesDir/projects/default`）
 * - `/root/.aharou` → `filesDir/aharou`（不含 `memory` 敏感子区）
 * - `/root/shared` → `filesDir/aharou-global/shared`
 * - `/root/<其他>` → `filesDir/rootfs/root/<其他>`
 */
object SandboxPathResolver {

    /**
     * 解析当前会话内的容器路径到宿主文件，并做 `canonicalFile` 根目录边界校验。
     *
     * [workspaceRoot] 可选传入会话当前工作区路径；未传时从 [BrowserWorkspaceFiles] 查询该
     * [sessionId] 已登记的工作区，再回退到默认项目工作区。
     */
    fun resolveSessionHostPath(
        sessionId: String,
        linuxPath: String,
        context: Context,
        workspaceRoot: String? = null,
    ): File? {
        val canonical = toCanonical(linuxPath) ?: return null
        val workspaceRelative = stripPrefix(canonical, "/root/workspace")
        if (workspaceRelative != null) {
            val wsDir = BrowserWorkspaceFiles.resolveLocalWorkspaceDir(
                context = context,
                explicitRoot = workspaceRoot,
                sessionId = sessionId,
            )
            val target = if (workspaceRelative.isEmpty()) wsDir else File(wsDir, workspaceRelative.trimStart('/'))
            return validateUnderAllowedRoot(target, wsDir, context)
        }
        return resolveGlobalHostPath(canonical, context, workspaceRoot)
    }

    /**
     * 无 [Context] 的旧签名保留兼容：无法确定宿主根目录时安全退化为 null（404）。
     */
    fun resolveHostPath(linuxPath: String): File? = null

    /**
     * 带 [Context]（及可选 [workspaceRoot]）的全局路径解析，解析后同样校验 canonical 边界。
     */
    fun resolveHostPath(
        linuxPath: String,
        context: Context,
        workspaceRoot: String? = null,
    ): File? {
        val canonical = toCanonical(linuxPath) ?: return null
        return resolveGlobalHostPath(canonical, context, workspaceRoot)
    }

    /**
     * 将各类容器路径前缀归一化为 `/root/…` 形式：
     * - `/var/aharou/<subdir>` 或旧式 `/var/minis/<subdir>` → `/root/<mapped>`
     * - `~/…` → `/root/…`
     * - `/root/…` → 原样
     */
    internal fun toCanonical(linuxPath: String): String? {
        val varMappings = mapOf(
            "workspace" to "/root/workspace",
            "attachments" to "/root/workspace",
            "offloads" to "/root/workspace",
            "browser" to "/root/workspace",
            "skills" to "/root/.aharou/skills",
            "memory" to "/root/.aharou/memory",
            "shared" to "/root/shared",
        )
        return when {
            linuxPath.startsWith("/var/aharou/") || linuxPath == "/var/aharou" -> {
                mapVarPrefix(linuxPath.removePrefix("/var/aharou"), varMappings)
            }
            linuxPath.startsWith("/var/minis/") || linuxPath == "/var/minis" -> {
                mapVarPrefix(linuxPath.removePrefix("/var/minis"), varMappings)
            }
            linuxPath == "~" -> "/root"
            linuxPath.startsWith("~/") -> "/root/" + linuxPath.removePrefix("~/")
            linuxPath.startsWith("/root/") || linuxPath == "/root" -> linuxPath
            else -> null
        }
    }

    private fun mapVarPrefix(rawRest: String, mappings: Map<String, String>): String? {
        val rest = rawRest.trimStart('/')
        val topDir = rest.substringBefore('/')
        val mappedRoot = mappings[topDir] ?: return null
        val tail = rest.removePrefix(topDir)
        return mappedRoot + tail
    }

    private fun resolveGlobalHostPath(
        canonical: String,
        context: Context,
        workspaceRoot: String?,
    ): File? {
        val filesDir = context.filesDir

        // /root/workspace → 真实工作区目录（不再落空 rootfs/root/workspace 或幽灵目录）
        stripPrefix(canonical, "/root/workspace")?.let { rel ->
            val base = BrowserWorkspaceFiles.resolveLocalWorkspaceDir(
                context = context,
                explicitRoot = workspaceRoot,
            )
            val target = if (rel.isEmpty()) base else File(base, rel.trimStart('/'))
            return validateUnderAllowedRoot(target, base, context)
        }

        // /root/.aharou/memory 含 SECRETS.md 等私密记忆，禁止经浏览器 URL 映射读取
        if (stripPrefix(canonical, "/root/.aharou/memory") != null) {
            return null
        }

        // /root/.aharou → filesDir/aharou（兼容未迁移时的 filesDir/aicode）
        stripPrefix(canonical, "/root/.aharou")?.let { rel ->
            val newDir = File(filesDir, "aharou")
            val oldDir = File(filesDir, "aicode")
            val base = if (!newDir.exists() && oldDir.exists()) oldDir else newDir
            val target = if (rel.isEmpty()) base else File(base, rel.trimStart('/'))
            return validateUnderAllowedRoot(target, base, context)
        }

        // /root/shared → filesDir/aharou-global/shared
        stripPrefix(canonical, "/root/shared")?.let { rel ->
            val base = File(File(filesDir, "aharou-global"), "shared")
            val target = if (rel.isEmpty()) base else File(base, rel.trimStart('/'))
            return validateUnderAllowedRoot(target, base, context)
        }

        // 其余 /root/… → filesDir/rootfs/root/…
        stripPrefix(canonical, "/root")?.let { rel ->
            val base = File(File(filesDir, "rootfs"), "root")
            val target = if (rel.isEmpty()) base else File(base, rel.trimStart('/'))
            return validateUnderAllowedRoot(target, base, context)
        }

        return null
    }

    /**
     * 严格校验解析出的 [target] 规范化后仍位于 [allowedBase] 之内，且未落入宿主私有敏感目录，
     * 防止 `aharou://workspace/../../shared_prefs/...` 或软链跳出沙盒。
     */
    private fun validateUnderAllowedRoot(target: File, allowedBase: File, context: Context): File? {
        if (!BrowserWorkspaceFiles.isUnderRoot(target, allowedBase)) return null
        if (BrowserWorkspaceFiles.isPrivateSensitivePath(context, target)) return null
        return runCatching { target.canonicalFile }.getOrNull()
    }

    private fun stripPrefix(path: String, prefix: String): String? {
        if (!path.startsWith(prefix)) return null
        val rest = path.removePrefix(prefix)
        return if (rest.isEmpty() || rest.startsWith('/')) rest else null
    }
}
