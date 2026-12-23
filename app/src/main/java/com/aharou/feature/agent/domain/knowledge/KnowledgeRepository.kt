package com.aharou.feature.agent.domain.knowledge

import android.content.Context
import com.aharou.core.net.AppProxy
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.skill.market.SkillRepoAccess
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 共享知识库的本地副本：把源仓库里的 Markdown 拉到应用私有目录，供 [KnowledgeSearchTool] 检索。
 *
 * 只做「整棵目录树 → 本地镜像」这一件事，不起向量索引：知识库是纯文本、体量小，
 * 关键词检索足够，也省掉一个模型依赖。同步是全量对账式——远端删掉的文件本地也删掉，
 * 保证本地副本与仓库一致；内容逐字节比对，没变就不重写，避免无谓的磁盘写与 mtime 抖动。
 */
@Singleton
class KnowledgeRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val catalog: KnowledgeCatalog
) {
    // 与 RepoDataFetcher / SkillMarketRepository 保持一致的代理与超时配置：
    // 用户配了上游代理时，裸 client 会连不通（缺 proxyAuthenticator）。
    private val syncLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .proxyAuthenticator(AppProxy.okHttpAuthenticator)
        .build()

    fun rootDir(): File = File(context.filesDir, KNOWLEDGE_DIR)

    fun sourceDir(sourceId: String): File = File(rootDir(), sourceId)

    /** 这个源是否已经装到本地（有目录且有文件）。 */
    fun isInstalled(sourceId: String): Boolean {
        val dir = sourceDir(sourceId)
        return dir.isDirectory && dir.walkTopDown().any { it.isFile }
    }

    /** 卸载：只删本地副本，远端一点不动。 */
    fun uninstall(sourceId: String): Boolean {
        val dir = sourceDir(sourceId)
        removeDigest(sourceId)
        return dir.isDirectory && dir.deleteRecursively()
    }

    /** 同步全部已配置的源；任一源失败只记日志，不影响其他源。 */
    suspend fun syncAll() {
        catalog.load().sources.keys.forEach { id ->
            runCatching { sync(id) }.onFailure {
                FileLogger.w(TAG, "同步知识库源失败：$id", it)
            }
        }
    }

    /**
     * 同步单个源。返回 null 表示这次没同步成（源不存在、列不到文件树或网络不通），
     * 此时保留上一次的本地副本不动。
     */
    suspend fun sync(sourceId: String): SyncResult? =
        syncLocks.getOrPut(sourceId, ::Mutex).withLock { syncUnlocked(sourceId) }

    private suspend fun syncUnlocked(sourceId: String): SyncResult? = withContext(Dispatchers.IO) {
        val source = catalog.load().sources[sourceId] ?: return@withContext null
        if (source.repo.isBlank()) return@withContext null

        val coord = SkillRepoAccess.Coord(source.host, source.repo, source.branch)
        val treeBody = httpGetFirst(SkillRepoAccess.treeUrls(coord)) ?: return@withContext null
        val tree = SkillRepoAccess.parseTree(source.host, treeBody)
        if (tree.isEmpty()) return@withContext null

        val prefix = source.path.trim('/')
        // 排除的目录名按路径段匹配：微软那几个教学仓带了上百种语言的 translations/，
        // 不排除会把一次同步变成几千个文件。
        val excludes = source.exclude.map { it.trim('/') }.filter { it.isNotEmpty() }
        val remoteFiles = tree
            .filter { it.endsWith(".md", ignoreCase = true) }
            .filter { prefix.isEmpty() || it.startsWith("$prefix/") }
            .filter { excludes.none { name -> name in it.split('/') } }

        val dir = sourceDir(sourceId)
        if (remoteFiles.isEmpty() && dir.isDirectory && dir.walkTopDown().any { it.isFile }) return@withContext null
        val downloaded = linkedMapOf<File, String>()
        for (relative in remoteFiles) {
            val local = if (prefix.isEmpty()) relative else relative.removePrefix("$prefix/")
            val target = File(dir, local)
            if (!target.canonicalFile.toPath().startsWith(dir.canonicalFile.toPath())) return@withContext null
            downloaded[target] = httpGetFirst(SkillRepoAccess.fileUrls(coord, relative)) ?: return@withContext null
        }

        val kept = downloaded.keys.mapTo(HashSet()) { it.absolutePath }
        val staged = linkedMapOf<File, File>()
        val before = linkedMapOf<File, File?>()
        val oldDigest = savedDigest(sourceId)
        val backupDir = File(dir.parentFile, ".${dir.name}.sync-backup-${System.nanoTime()}")
        var backupPreserved = false
        var written = 0
        try {
            if (!backupDir.mkdirs() && !backupDir.isDirectory) error("Cannot create knowledge staging directory")
            val newDir = File(backupDir, "new")
            if (!newDir.mkdir() && !newDir.isDirectory) error("Cannot create knowledge staging directory")
            for ((target, body) in downloaded) {
                if (target.isFile && runCatching { target.readText(Charsets.UTF_8) }.getOrNull() == body) continue
                val temporary = File.createTempFile(".knowledge-", ".tmp", newDir)
                FileOutputStream(temporary).use { output ->
                    output.write(body.toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                staged[target] = temporary
            }
            val obsolete = if (dir.isDirectory) dir.walkTopDown()
                .filter {
                    it.isFile && it.absolutePath !in kept && it.extension.equals("md", true) &&
                        !Files.isSymbolicLink(it.toPath()) && it.canonicalFile.toPath().startsWith(dir.canonicalFile.toPath())
                }.toList() else emptyList()
            for (target in staged.keys) {
                val parent = target.parentFile ?: error("Knowledge target has no parent")
                if (!parent.isDirectory && !parent.mkdirs()) error("Cannot create knowledge directory")
            }
            for ((target, temporary) in staged) {
                val backup = if (target.isFile) File(backupDir, "old/${target.relativeTo(dir).path}") else null
                before[target] = backup
                if (backup != null) {
                    backup.parentFile?.mkdirs()
                    Files.move(target.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                val next = File(backupDir, "new/${target.relativeTo(dir).path}")
                next.parentFile?.mkdirs()
                Files.move(temporary.toPath(), next.toPath(), StandardCopyOption.REPLACE_EXISTING)
                staged[target] = next
                written++
            }
            for (file in obsolete) {
                val backup = File(backupDir, "old/${file.relativeTo(dir).path}")
                backup.parentFile?.mkdirs()
                if (file.isDirectory) error("Knowledge path is a directory: ${file.name}")
                before[file] = backup
                Files.move(file.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            for ((target, stagedFile) in staged) {
                Files.move(stagedFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            val digest = SkillRepoAccess.treeDigest(source.host, treeBody)
            if (digest != null && !saveDigest(sourceId, digest)) error("Cannot save knowledge source digest")
            backupDir.deleteRecursively()
            SyncResult(docs = remoteFiles.size, written = written, removed = obsolete.size)
        } catch (e: Exception) {
            var restored = true
            for ((target, backup) in before.entries.toList().asReversed()) {
                val ok = runCatching {
                    if (backup == null) Files.deleteIfExists(target.toPath())
                    else {
                        if (!backup.isFile) error("Knowledge backup missing: ${target.name}")
                        target.parentFile?.mkdirs()
                        Files.move(backup.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }.isSuccess
                restored = restored && ok
            }
            val digestRestored = when {
                oldDigest == null && savedDigest(sourceId) == null -> true
                oldDigest == null -> writeDigests(readDigests() - sourceId)
                else -> saveDigest(sourceId, oldDigest)
            }
            if (!restored || !digestRestored) {
                backupPreserved = true
                FileLogger.e(TAG, "知识库回滚未能全部恢复，备份已保留：$sourceId", e)
            }
            null
        } finally {
            staged.values.forEach { it.delete() }
            if (!backupPreserved) runCatching { backupDir.deleteRecursively() }
        }
    }

    /**
     * 拉一次远端文件树算指纹，用来判断已安装的源有没有新版。
     * 网络不通、或者响应里没有 blob sha 时返回 null（界面就当「没变化」）。
     */
    suspend fun remoteDigest(sourceId: String): String? = withContext(Dispatchers.IO) {
        val source = catalog.load().sources[sourceId] ?: return@withContext null
        if (source.repo.isBlank()) return@withContext null
        val coord = SkillRepoAccess.Coord(source.host, source.repo, source.branch)
        httpGetFirst(SkillRepoAccess.treeUrls(coord))
            ?.let { SkillRepoAccess.treeDigest(source.host, it) }
    }

    /** 上次同步成功时记下的指纹；本功能上线前装的源没有记录，返回 null。 */
    fun savedDigest(sourceId: String): String? = readDigests()[sourceId]

    /** 本地已同步的文档清单；[sourceId] 为空时列全部源。 */
    fun documents(sourceId: String? = null): List<KnowledgeDoc> {
        val names = catalog.load().sources.mapValues { it.value.displayName(appLanguage) }
        val sources = if (sourceId != null) listOf(sourceId) else names.keys.toList()
        val out = mutableListOf<KnowledgeDoc>()
        for (id in sources) {
            val dir = sourceDir(id)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) }
                .forEach { file ->
                    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                    out.add(
                        KnowledgeDoc(
                            sourceId = id,
                            sourceName = names[id] ?: id,
                            path = file.relativeTo(dir).path,
                            title = titleOf(text, file.nameWithoutExtension),
                            size = file.length()
                        )
                    )
                }
        }
        return out.sortedWith(compareBy({ it.sourceId }, { it.path }))
    }

    /**
     * 关键词检索：逐篇统计命中次数（次数越多排越前），返回命中处的上下文片段。
     * 知识库是纯 Markdown、体量小，全扫一遍比维护索引简单且不会漂。
     */
    fun search(query: String, limit: Int = 5): List<KnowledgeHit> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        val names = catalog.load().sources.mapValues { it.value.displayName(appLanguage) }
        val hits = mutableListOf<KnowledgeHit>()

        rootDir().listFiles().orEmpty().filter { it.isDirectory }.forEach { dir ->
            val sourceId = dir.name
            dir.walkTopDown().filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) }
                .forEach { file ->
                    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
                    val lower = text.lowercase()
                    val first = lower.indexOf(needle)
                    if (first < 0) return@forEach
                    var count = 0
                    var cursor = first
                    while (cursor >= 0) {
                        count++
                        cursor = lower.indexOf(needle, cursor + needle.length)
                    }
                    val start = (first - SNIPPET_LEAD).coerceAtLeast(0)
                    val end = (first + needle.length + SNIPPET_TAIL).coerceAtMost(text.length)
                    hits.add(
                        KnowledgeHit(
                            sourceId = sourceId,
                            sourceName = names[sourceId] ?: sourceId,
                            path = file.relativeTo(dir).path,
                            title = titleOf(text, file.nameWithoutExtension),
                            snippet = text.substring(start, end).replace(Regex("\\s+"), " ").trim(),
                            score = count
                        )
                    )
                }
        }
        return hits.sortedWith(compareByDescending<KnowledgeHit> { it.score }.thenBy { it.path }).take(limit)
    }

    /** 指纹存成一行一个 `源id=摘要`，跟着本地副本走：放在知识库根目录下，但它是文件，不会被当成源目录扫。 */
    private fun digestFile(): File = File(rootDir(), DIGEST_FILE)

    private fun readDigests(): Map<String, String> = runCatching {
        digestFile().takeIf { it.isFile }?.readLines(Charsets.UTF_8).orEmpty()
            .mapNotNull { line ->
                val at = line.indexOf('=')
                if (at <= 0) null else line.substring(0, at) to line.substring(at + 1)
            }
            .toMap()
    }.getOrDefault(emptyMap())

    private fun saveDigest(sourceId: String, digest: String): Boolean =
        writeDigests(readDigests() + (sourceId to digest))

    private fun removeDigest(sourceId: String) {
        val all = readDigests()
        if (sourceId in all) writeDigests(all - sourceId)
    }

    private fun writeDigests(all: Map<String, String>): Boolean {
        val target = digestFile()
        var temporary: File? = null
        return try {
            val parent = target.absoluteFile.parentFile ?: return false
            if (!parent.isDirectory && !parent.mkdirs()) return false
            temporary = File.createTempFile(".knowledge-digest-", ".tmp", parent)
            FileOutputStream(temporary).use { output ->
                output.write(all.entries.joinToString("\n") { "${it.key}=${it.value}" }.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (e: Exception) {
            FileLogger.w(TAG, "写入知识库摘要失败", e)
            false
        } finally {
            temporary?.delete()
        }
    }

    /** 当前界面语言；per-app 语言下取配置里的语言，别用进程 Locale。 */
    private val appLanguage: String
        get() = context.resources.configuration.locales[0].language

    /** 标题优先取 frontmatter 的 `title:`，其次正文首个 `#` 级标题，都没有用文件名。 */
    private fun titleOf(text: String, fallback: String): String {
        val front = Regex("(?m)^title\\s*:\\s*(.+)$").find(text)?.groupValues?.get(1)?.trim()
        if (!front.isNullOrEmpty()) return front.trim('"', '\'')
        val heading = Regex("(?m)^#\\s+(.+)$").find(text)?.groupValues?.get(1)?.trim()
        if (!heading.isNullOrEmpty()) return heading
        return fallback
    }

    /** 依次尝试候选节点，返回第一个成功的结果；全失败返回 null。 */
    private suspend fun httpGetFirst(urls: List<String>): String? {
        urls.forEach { url -> httpGet(url)?.let { return it } }
        return null
    }

    private suspend fun httpGet(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        }.getOrElse { error ->
            FileLogger.d(TAG, "请求失败 $url：${error.message}")
            null
        }
    }

    /** 一次同步的结果。[docs] 是远端篇数，[written] 是实际落盘的篇数。 */
    data class SyncResult(val docs: Int, val written: Int, val removed: Int)

    private companion object {
        const val TAG = "KnowledgeRepository"
        const val USER_AGENT = "aharou-android"

        /** 与容器内的 `~/.aharou` 对应：filesDir/aharou/knowledge/<源 id>/。 */
        const val KNOWLEDGE_DIR = "aharou/knowledge"

        /** 知识库里各源上次同步时的内容指纹。 */
        const val DIGEST_FILE = "digests.txt"

        const val SNIPPET_LEAD = 80
        const val SNIPPET_TAIL = 160
    }
}
