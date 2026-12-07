package com.aharou.feature.agent.domain.tool

import java.io.File

/**
 * IM 发送工具的路径解析与宿主敏感目录隔离。
 *
 * 模型常传容器视角路径（`~/workspace/...`、`~/shared/...` 或相对路径），而宿主没有 `/root/workspace`；
 * 同时参数也可能直接指向宿主文件系统，必须阻断应用私有区的数据库、偏好设置与各类密钥文件被当作普通附件外发。
 */
internal object ImOutboundFileGuard {

    private const val CONTAINER_WS = "/root/workspace"
    private const val CONTAINER_SHARED = "/root/shared"
    private const val CONTAINER_AHAROU = "/root/.aharou"
    private const val CONTAINER_AICODE = "/root/.aicode"
    private const val CONTAINER_MEMORY = "/root/.aharou/memory"

    /** 应用数据根（`/data/data/<pkg>` 或 `/data/user/<uId>/<pkg>`）下严禁外发的内部子目录。 */
    private val SENSITIVE_DATA_ROOT_DIRS = setOf(
        "shared_prefs",
        "databases",
        "datastore",
        "no_backup",
        "code_cache"
    )

    /** `files/` 下严禁外发的敏感目录前缀（相对 `files/`）。 */
    private val SENSITIVE_FILES_DIR_PREFIXES = listOf(
        "remotedevice",
        "datastore",
        "aharou/memory-repo",
        "aharou-global/napcat"
    )

    /** `files/` 下严禁外发的凭据文件精确相对路径。 */
    private val SENSITIVE_FILES_EXACT = setOf(
        "aharou/.git-credentials",
        "aharou/git-credentials",
        "aicode/.git-credentials",
        "aicode/git-credentials",
        "aharou-global/memory/SECRETS.md",
        "aharou/memory/SECRETS.md"
    )

    private val SENSITIVE_TAIL_PATTERNS = listOf(
        "/files/remotedevice/",
        "/files/datastore/",
        "/files/aharou/.git-credentials",
        "/files/aharou/git-credentials",
        "/files/aharou/memory/SECRETS.md",
        "/files/aharou-global/memory/SECRETS.md",
        "/.aharou/.git-credentials",
        "/.aharou/git-credentials",
        "/.aharou/memory/SECRETS.md"
    )

    private val ANDROID_APP_DATA_ROOT = Regex("^/data/(?:data|user/\\d+|user_de/\\d+)/[^/]+$")
    private val ANDROID_APP_DATA_PREFIX = Regex("^(/data/(?:data|user/\\d+|user_de/\\d+)/[^/]+)(?:/|$)")

    sealed interface Resolution {
        data class Ok(val file: File) : Resolution
        data class Denied(val message: String) : Resolution
        data class NotFound(val message: String) : Resolution
    }

    fun resolveAndValidate(rawPath: String, projectRoot: String? = null): Resolution {
        val trimmed = rawPath.trim()
        val workspaceDir = projectRoot?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)
        val appFilesDir = inferAppFilesDir(workspaceDir)
        val candidate = mapToHostFile(trimmed, workspaceDir, appFilesDir)

        val canonical = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        denyReason(canonical, workspaceDir, appFilesDir)?.let { return Resolution.Denied(it) }

        if (!canonical.exists() || !canonical.isFile) {
            return Resolution.NotFound("文件不存在：$trimmed")
        }
        return Resolution.Ok(canonical)
    }

    private fun mapToHostFile(path: String, workspaceDir: File?, appFilesDir: File?): File {
        val expanded = when {
            path == "~" -> "/root"
            path.startsWith("~/") -> "/root/" + path.removePrefix("~/")
            else -> path
        }

        stripSegmentPrefix(expanded, CONTAINER_WS)?.let { rel ->
            if (workspaceDir != null) {
                return if (rel.isEmpty()) workspaceDir else File(workspaceDir, rel)
            }
        }

        stripSegmentPrefix(expanded, CONTAINER_SHARED)?.let { rel ->
            val sharedBase = appFilesDir?.let { File(it, "aharou-global/shared") }
            if (sharedBase != null) {
                return if (rel.isEmpty()) sharedBase else File(sharedBase, rel)
            }
        }

        stripSegmentPrefix(expanded, CONTAINER_MEMORY)?.let { rel ->
            val memBase = appFilesDir?.let { File(it, "aharou-global/memory") }
            if (memBase != null) {
                return if (rel.isEmpty()) memBase else File(memBase, rel)
            }
        }

        stripSegmentPrefix(expanded, CONTAINER_AHAROU)?.let { rel ->
            val aharouBase = appFilesDir?.let { File(it, "aharou") }
            if (aharouBase != null) {
                return if (rel.isEmpty()) aharouBase else File(aharouBase, rel)
            }
        }

        stripSegmentPrefix(expanded, CONTAINER_AICODE)?.let { rel ->
            val aharouBase = appFilesDir?.let { File(it, "aharou") }
            if (aharouBase != null) {
                return if (rel.isEmpty()) aharouBase else File(aharouBase, rel)
            }
        }

        val literal = File(path)
        if (literal.isAbsolute) {
            if (literal.exists() || appFilesDir == null) return literal
            val rootfsCandidate = File(File(appFilesDir, "rootfs"), path.trimStart('/'))
            return if (rootfsCandidate.exists()) rootfsCandidate else literal
        }

        return if (workspaceDir != null) File(workspaceDir, path) else literal
    }

    /**
     * 从会话 `projectRoot` 反推宿主 `filesDir`：内部工作区固定位于 `<filesDir>/projects/<name>`。
     * 外部工作区或单测临时目录不满足此结构时返回 null，后续退回按路径结构识别 Android 私有数据区。
     */
    private fun inferAppFilesDir(workspaceDir: File?): File? {
        val ws = workspaceDir?.let { dir -> runCatching { dir.canonicalFile }.getOrElse { dir.absoluteFile } }
            ?: return null
        val parent = ws.parentFile ?: return null
        if (parent.name == "projects") {
            val grandParent = parent.parentFile
            if (grandParent != null && grandParent.name == "files") return grandParent
        }
        var cur: File? = ws
        while (cur != null) {
            val p = cur.parentFile
            if (cur.name == "files" && p != null && ANDROID_APP_DATA_ROOT.matches(p.path.replace('\\', '/'))) {
                return cur
            }
            cur = p
        }
        return null
    }

    private fun denyReason(canonical: File, workspaceDir: File?, appFilesDir: File?): String? {
        val normPath = canonical.path.replace('\\', '/')
        val wsCanonicalPath = workspaceDir
            ?.let { dir -> runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } }
            ?.replace('\\', '/')
            ?.trimEnd('/')

        val appDataRoot = appFilesDir?.parentFile
            ?.let { dir -> runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } }
            ?.replace('\\', '/')
            ?.trimEnd('/')

        if (appDataRoot != null) {
            checkUnderAppDataRoot(normPath, appDataRoot, wsCanonicalPath)?.let { return it }
        }

        ANDROID_APP_DATA_PREFIX.find(normPath)?.let { m ->
            val matchedRoot = m.groupValues[1].trimEnd('/')
            checkUnderAppDataRoot(normPath, matchedRoot, wsCanonicalPath)?.let { return it }
        }

        val insideWorkspace = wsCanonicalPath != null &&
            (normPath == wsCanonicalPath || normPath.startsWith("$wsCanonicalPath/"))
        if (!insideWorkspace && matchesStandaloneSensitivePattern(normPath)) {
            return "安全限制：禁止外发应用内部敏感存储或凭据文件"
        }
        return null
    }

    private fun checkUnderAppDataRoot(
        normPath: String,
        appDataRoot: String,
        wsCanonicalPath: String?
    ): String? {
        val relToData = stripSegmentPrefix(normPath, appDataRoot) ?: return null
        if (relToData.isEmpty()) return "安全限制：禁止访问应用内部数据根目录"

        val topSegment = relToData.substringBefore('/')
        if (topSegment in SENSITIVE_DATA_ROOT_DIRS) {
            return "安全限制：禁止外发应用内部敏感目录（$topSegment）中的文件"
        }

        if (topSegment == "files") {
            val relToFiles = relToData.removePrefix("files").trimStart('/')
            if (wsCanonicalPath != null &&
                (normPath == wsCanonicalPath || normPath.startsWith("$wsCanonicalPath/"))
            ) {
                return null
            }
            if (isSensitiveUnderFiles(relToFiles)) {
                return "安全限制：禁止外发应用内部凭据或私有配置存储中的文件"
            }
        }
        return null
    }

    private fun isSensitiveUnderFiles(relToFiles: String): Boolean {
        if (relToFiles.isEmpty()) return true
        if (relToFiles in SENSITIVE_FILES_EXACT) return true
        if (SENSITIVE_FILES_DIR_PREFIXES.any { prefix ->
                relToFiles == prefix || relToFiles.startsWith("$prefix/")
            }
        ) {
            return true
        }
        val fileName = relToFiles.substringAfterLast('/')
        if (relToFiles.startsWith("aharou/") || relToFiles.startsWith("aicode/")) {
            if (fileName.startsWith("git-credentials") || fileName.startsWith(".git-credentials")) {
                return true
            }
        }
        return false
    }

    private fun matchesStandaloneSensitivePattern(normPath: String): Boolean {
        val segments = normPath.split('/').filter { it.isNotEmpty() }
        if (segments.any { it in SENSITIVE_DATA_ROOT_DIRS }) return true
        return SENSITIVE_TAIL_PATTERNS.any { pattern ->
            normPath.contains(pattern) || normPath.endsWith(pattern.trimEnd('/'))
        }
    }

    private fun stripSegmentPrefix(path: String, prefix: String): String? {
        val cleanPrefix = prefix.trimEnd('/')
        if (!path.startsWith(cleanPrefix)) return null
        val rest = path.substring(cleanPrefix.length)
        return when {
            rest.isEmpty() -> ""
            rest.startsWith('/') -> rest.trimStart('/')
            else -> null
        }
    }
}
