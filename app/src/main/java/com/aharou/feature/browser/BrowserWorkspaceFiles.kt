package com.aharou.feature.browser

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 浏览器本地工作区文件与虚拟域（`https://appassets.aharou.local/...`、`aharou://`、`minis://`）路由辅助。
 *
 * 为什么要把本地 HTML 的 `file://` 重写到虚拟 HTTPS 域：
 * 关闭 `allowFileAccessFromFileURLs` 后，直接用 `file://` 打开工作区 HTML 会让页面内同目录的
 * CSS / JS / 图片因跨文件源策略加载失败；映射到虚拟域并由 `shouldInterceptRequest` 做 canonical
 * 根目录边界校验后，既保留完整的同工作区相对资源预览，又彻底阻断页面跨出工作区读取应用私有凭据。
 */
internal object BrowserWorkspaceFiles {

    /** 本地工作区与远程预览副本的受控虚拟源域名。 */
    const val VIRTUAL_HOST = "appassets.aharou.local"
    const val WORKSPACE_URL_PREFIX = "/workspace/"
    const val PREVIEW_URL_PREFIX = "/preview/"

    private val sessionWorkspaces = ConcurrentHashMap<String, String>()

    /** 记录会话与真实工作区根目录的绑定关系。 */
    fun bindSessionWorkspace(sessionId: String?, workspaceRoot: String?) {
        val sid = sessionId?.takeIf { it.isNotBlank() } ?: return
        val root = workspaceRoot?.takeIf { it.isNotBlank() } ?: return
        sessionWorkspaces[sid] = root
    }

    /** 查询会话已绑定的工作区路径（未绑定时返回 null）。 */
    fun workspaceForSession(sessionId: String?): String? =
        sessionId?.takeIf { it.isNotBlank() }?.let { sessionWorkspaces[it] }

    /**
     * 解析当前有效的本地可写工作区目录。
     *
     * 优先级：显式或会话绑定的本地路径 → 全局当前工作区（本地目录）→ `filesDir/projects/default` 兜底
     *（例如远程 SSH 模式下 `currentPath()` 是远端路径、宿主上不可直接作为本地下载目录时）。
     */
    fun resolveLocalWorkspaceDir(
        context: Context,
        explicitRoot: String? = null,
        sessionId: String? = null,
        fallbackCurrentPath: (() -> String?)? = null,
    ): File {
        val candidates = listOfNotNull(
            explicitRoot?.takeIf { it.isNotBlank() },
            workspaceForSession(sessionId),
            fallbackCurrentPath?.invoke()?.takeIf { it.isNotBlank() },
        )
        for (raw in candidates) {
            val dir = usableLocalWorkspaceCandidate(context, raw)
            if (dir != null) return dir.apply { mkdirs() }
        }
        return File(File(context.filesDir, "projects"), "default").apply { mkdirs() }
    }

    private fun usableLocalWorkspaceCandidate(context: Context, rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (!trimmed.startsWith("/") || trimmed == "/") return null
        val file = File(trimmed)
        if (isPrivateSensitivePath(context, file)) return null
        if (file.isDirectory) return file
        val projectsDir = File(context.filesDir, "projects")
        if (isUnderRoot(file, projectsDir)) return file
        // 父目录在宿主上真实存在且可写时才认定为本地工作区，避免把远程 SSH 的 `/home/...` 误建到宿主上。
        val parent = file.parentFile
        return if (parent != null && parent.isDirectory && parent.canWrite()) file else null
    }

    /** 生成目录内不重名的目标文件：`name.ext` → `name-1.ext` → `name-2.ext`。 */
    fun uniqueFile(dir: File, rawName: String): File {
        dir.mkdirs()
        val cleanName = sanitizeFilename(rawName)
        var f = File(dir, cleanName)
        if (!f.exists()) return f
        val base = cleanName.substringBeforeLast('.', cleanName)
        val ext = if (cleanName.contains('.')) cleanName.substringAfterLast('.', "") else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, if (ext.isEmpty()) "$base-$i" else "$base-$i.$ext")
            i++
        }
        return f
    }

    /** 剥离文件名中的路径分隔符，防止服务端/JS 传入 `../` 逃出目标下载目录。 */
    fun sanitizeFilename(rawName: String): String {
        val leaf = rawName.replace('\\', '/').substringAfterLast('/').trim()
        return if (leaf.isEmpty() || leaf == "." || leaf == "..") "download.bin" else leaf
    }

    /** 把宿主落盘文件格式化为模型可直接传给 `readFile` / `Bash` 的路径（工作区内优先给出 `~/workspace/...`）。 */
    fun formatAgentReadablePath(file: File, workspaceDir: File?): String {
        if (workspaceDir != null && isUnderRoot(file, workspaceDir)) {
            val base = runCatching { workspaceDir.canonicalPath }.getOrElse { workspaceDir.absolutePath }.trimEnd('/')
            val self = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            val rel = self.removePrefix(base).trimStart('/')
            if (rel.isNotEmpty()) return "~/workspace/$rel"
        }
        return file.absolutePath
    }

    /**
     * `canonicalFile` 边界校验：[candidate] 解析软链与 `..` 后必须等于 [allowedRoot] 或位于其子路径下。
     */
    fun isUnderRoot(candidate: File, allowedRoot: File): Boolean {
        val baseCanonical = runCatching { allowedRoot.canonicalFile.path }.getOrNull()?.trimEnd(File.separatorChar)
            ?: return false
        val targetCanonical = runCatching { candidate.canonicalFile.path }.getOrNull()
            ?: return false
        return targetCanonical == baseCanonical || targetCanonical.startsWith(baseCanonical + File.separator)
    }

    /**
     * 判断路径是否指向应用私有敏感配置区（`shared_prefs`、`databases`、记忆与凭据库、`remotedevice` 等）。
     *
     * 即使某处收到裸 `file://` 请求，只要命中敏感目录也一律拦截，防止本地页面或诱导链接窃取宿主密钥。
     */
    fun isPrivateSensitivePath(context: Context?, candidate: File): Boolean {
        val canonical = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        val normalized = canonical.path.replace('\\', '/')
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "shared_prefs" || it == "databases" || it == "datastore" }) {
            return true
        }
        if (normalized.contains("/aharou-global/memory") ||
            normalized.contains("/files/aharou/memory") ||
            normalized.contains("/files/aicode/memory") ||
            normalized.contains("/files/remotedevice") ||
            normalized.contains("/.aicode/git-credentials")
        ) {
            return true
        }
        if (context != null) {
            val dataDir = context.filesDir.parentFile ?: return false
            val protectedRoots = listOf(
                File(dataDir, "shared_prefs"),
                File(dataDir, "databases"),
                File(dataDir, "datastore"),
                File(File(context.filesDir, "aharou-global"), "memory"),
                File(File(context.filesDir, "aharou"), "memory"),
                File(context.filesDir, "remotedevice"),
            )
            if (protectedRoots.any { isUnderRoot(canonical, it) }) return true
        }
        return false
    }

    /**
     * 将本地 `file://` URL 重写为受控虚拟源 URL（`https://appassets.aharou.local/...`），
     * 若目标指向私有敏感目录则返回阻止页 `about:blank`。
     *
     * - 位于当前工作区内的文件 → `https://appassets.aharou.local/workspace/<相对路径>`（支持同工作区 CSS/JS/图片相对引用）；
     * - 远程 SSH `copyToLocal` 落在应用 `cacheDir` 的单文件预览副本 → `https://appassets.aharou.local/preview/<文件名>`；
     * - 其它非敏感外部本地文件（如用户外部目录）→ 若能归入工作区则走工作区虚拟源，否则拒绝敏感区后保持受控拦截。
     */
    fun rewriteFileUrlIfNeeded(
        rawUrl: String,
        context: Context?,
        workspaceDir: File?,
    ): String {
        if (!rawUrl.startsWith("file://", ignoreCase = true)) return rawUrl
        val uri = runCatching { android.net.Uri.parse(rawUrl) }.getOrNull() ?: return "about:blank"
        val decodedPath = uri.path ?: android.net.Uri.decode(rawUrl.substring(7).substringBefore('?').substringBefore('#'))
        if (decodedPath.isBlank()) return "about:blank"
        val targetFile = File(decodedPath)
        if (isPrivateSensitivePath(context, targetFile)) {
            return "about:blank"
        }
        val queryAndFrag = buildString {
            uri.encodedQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
            uri.encodedFragment?.takeIf { it.isNotEmpty() }?.let { append('#').append(it) }
        }
        if (workspaceDir != null && isUnderRoot(targetFile, workspaceDir)) {
            val rel = relativePathUnder(targetFile, workspaceDir)
            if (rel != null) {
                val encodedRel = rel.split('/').joinToString("/") { android.net.Uri.encode(it) }
                return "https://$VIRTUAL_HOST$WORKSPACE_URL_PREFIX$encodedRel$queryAndFrag"
            }
        }
        if (context != null && isUnderRoot(targetFile, context.cacheDir)) {
            val rel = relativePathUnder(targetFile, context.cacheDir)
            if (rel != null) {
                val encodedRel = rel.split('/').joinToString("/") { android.net.Uri.encode(it) }
                return "https://$VIRTUAL_HOST$PREVIEW_URL_PREFIX$encodedRel$queryAndFrag"
            }
        }
        // 若位于 filesDir/projects/<某工作区>/... 但当前 workspaceDir 尚未切过去，按该工作区并非敏感区安全放行到对应工作区或拦截。
        if (context != null) {
            val projectsRoot = File(context.filesDir, "projects")
            if (isUnderRoot(targetFile, projectsRoot)) {
                val relToProjects = relativePathUnder(targetFile, projectsRoot)
                if (relToProjects != null && relToProjects.contains('/')) {
                    val wsName = relToProjects.substringBefore('/')
                    val wsRoot = File(projectsRoot, wsName)
                    val innerRel = relToProjects.substringAfter('/')
                    val encodedWs = android.net.Uri.encode(wsName)
                    val encodedInner = innerRel.split('/').joinToString("/") { android.net.Uri.encode(it) }
                    if (wsRoot.isDirectory) {
                        return "https://$VIRTUAL_HOST/projects/$encodedWs/$encodedInner$queryAndFrag"
                    }
                }
            }
        }
        return rawUrl
    }

    /** 解析虚拟域 `https://appassets.aharou.local/...` 请求对应的宿主本地文件（严格校验 canonical 边界）。 */
    fun resolveVirtualHostFile(
        uri: android.net.Uri,
        context: Context?,
        workspaceDir: File?,
    ): File? {
        if (!uri.host.equals(VIRTUAL_HOST, ignoreCase = true)) return null
        val rawPath = uri.path ?: return null
        return when {
            rawPath.startsWith(WORKSPACE_URL_PREFIX) -> {
                val root = workspaceDir ?: return null
                val rel = rawPath.removePrefix(WORKSPACE_URL_PREFIX)
                resolveUnderAllowedRoot(root, rel, context)
            }
            rawPath.startsWith(PREVIEW_URL_PREFIX) -> {
                val cacheRoot = context?.cacheDir ?: return null
                val rel = rawPath.removePrefix(PREVIEW_URL_PREFIX)
                // cacheDir 下仅放行远程预览生成的临时文件或非敏感文件，不放行任意子目录越界
                resolveUnderAllowedRoot(cacheRoot, rel, context)
            }
            rawPath.startsWith("/projects/") -> {
                val projectsRoot = context?.filesDir?.let { File(it, "projects") } ?: return null
                val rest = rawPath.removePrefix("/projects/")
                val wsName = rest.substringBefore('/', "")
                val innerRel = rest.substringAfter('/', "")
                if (wsName.isEmpty() || innerRel.isEmpty()) return null
                val wsRoot = File(projectsRoot, wsName)
                if (!isUnderRoot(wsRoot, projectsRoot)) return null
                resolveUnderAllowedRoot(wsRoot, innerRel, context)
            }
            else -> null
        }
    }

    private fun resolveUnderAllowedRoot(root: File, relativePath: String, context: Context?): File? {
        if (relativePath.isEmpty()) return null
        val candidate = File(root, relativePath)
        if (!isUnderRoot(candidate, root)) return null
        if (isPrivateSensitivePath(context, candidate)) return null
        return candidate.canonicalFile.takeIf { it.isFile }
    }

    private fun relativePathUnder(target: File, root: File): String? {
        val base = runCatching { root.canonicalFile.path }.getOrNull()?.trimEnd(File.separatorChar) ?: return null
        val self = runCatching { target.canonicalFile.path }.getOrNull() ?: return null
        if (self == base) return ""
        if (!self.startsWith(base + File.separator)) return null
        return self.substring(base.length + 1).replace(File.separatorChar, '/')
    }

    /**
     * If the HTML lacks a `<meta name="viewport">`, splice one in matching
     * the agent's CSS-px viewport. Leaves pages that already declare a
     * viewport untouched so author intent (e.g. `width=1200`) wins.
     */
    fun ensureMetaViewport(html: ByteArray, cssWidth: Int): java.io.InputStream {
        val text = String(html, Charsets.UTF_8)
        if (text.contains("name=\"viewport\"", ignoreCase = true) ||
            text.contains("name='viewport'", ignoreCase = true)
        ) {
            return text.toByteArray(Charsets.UTF_8).inputStream()
        }
        val meta = "<meta name=\"viewport\" content=\"width=$cssWidth, initial-scale=1.0, user-scalable=yes\">"
        val headIdx = text.indexOf("<head", ignoreCase = true).takeIf { it >= 0 }?.let {
            text.indexOf('>', it).takeIf { gt -> gt >= 0 }?.plus(1)
        }
        val rewritten = if (headIdx != null) {
            text.substring(0, headIdx) + meta + text.substring(headIdx)
        } else {
            "$meta$text"
        }
        return rewritten.toByteArray(Charsets.UTF_8).inputStream()
    }

    fun guessMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js", "mjs" -> "application/javascript"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "pdf" -> "application/pdf"
            "txt", "md" -> "text/plain"
            "xml" -> "text/xml"
            else -> "application/octet-stream"
        }
    }
}
