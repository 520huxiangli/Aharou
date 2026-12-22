package com.aharou.core.memory

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.core.util.SecretMasker
import com.aharou.core.util.TextSanitizer
import com.aharou.core.util.writeTextSafely
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aharou 记忆框架（只带机制、零隐私——空模板 + 运行时自建）。
 *
 * 文件位于 `<filesDir>/aharou-global/memory/`，与 SOUL.md 同目录；
 * 该目录已绑定进容器 `/root/.aharou/memory`，Agent 用文件/shell 也能读写。
 *
 * 结构：
 *  - `CORE.md`         核心档案（长期记住的关键信息）
 *  - `GLOBAL.md`       全局记忆（可选，用户/AI 维护）
 *  - `LOG-YYYY-MM-DD.md` 每日日志（append）
 *  - `facts.json`      事实库（append：{t, src, text}）
 *  - `mindstream.jsonl` 心流（append）
 */
@Singleton
class AharouMemoryStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    companion object {
        private const val TAG = "AharouMemory"

        /** 注入提示词时日志尾巴上限（字符）。 */
        private const val MAX_LOG_TAIL_CHARS = 1600

        /**
         * 核心档案 / 全局记忆单段的注入上限（字符）。
         *
         * 两份档案原先无上限、每轮整份进提示词，长期积累后会把系统提示挤爆、每轮白烧 token；
         * 只截今日日志不够。头尾各留一半：CORE 的行为红线在开头，最新结论一般在结尾。
         */
        private const val MAX_ARCHIVE_CHARS = 6000

        /** 日文件保留天数：超过就并进月归档。 */
        private const val LOG_RETENTION_DAYS = 7L

        /** 上次蒸馏日期（yyyy-MM-dd），用于把规则蒸馏限成一天一次。 */
        private const val KEY_LAST_DISTILL = "last_distill_day"

        /** 上次 AI 蒸馏时间（毫秒），用于「距上次多久才再蒸一次」。 */
        private const val KEY_LAST_DISTILL_AT = "last_distill_at_ms"

        /**
         * 读改写类操作的进程内互斥。
         *
         * 本类有几处直接在外部 new 实例（配置通道、设置页），所以锁必须挂在 companion 上，
         * 锁实例自己挡不住跨实例并发。这些方法都是「读整个文件 → 改 → 整文件写回」，
         * 不加锁时后写的会把先写的条目直接覆盖掉。
         */
        private val FILE_LOCK = Any()

        private val factsJson = Json { encodeDefaults = true }

        /** 事实库内存快照缓存，避免连续读取时反复解析。 */
        private data class CachedFacts(
            val path: String,
            val lastModified: Long,
            val length: Long,
            val items: List<FactRecord>,
        )

        private var cachedFacts: CachedFacts? = null

        private val DEFAULT_CORE = """
            # 核心档案

            （在这里记录需要长期记住的核心信息：用户偏好、重要约定、关键事实。可被 AI 通过 memory 工具更新。）
        """.trimIndent() + "\n"
    }

    /** 记忆根目录（宿主侧；容器内 = /root/.aharou/memory）。 */
    val dir: File = File(File(context.filesDir, "aharou-global"), "memory")

    init {
        // 旧版 memory 工具的全局记忆曾落在 filesDir/aharou/memory：那个路径既被容器里
        // /root/.aharou/memory 的子挂载挡住，也不在设置 → 记忆页的读取范围内。
        // 一次性并入 canonical 目录，只搬不删。
        runCatching {
            val legacy = File(File(context.filesDir, "aharou"), "memory")
            if (legacy.isDirectory) {
                dir.mkdirs()
                legacy.listFiles { f -> f.isFile && f.extension == "md" }?.forEach { src ->
                    val dst = File(dir, src.name)
                    if (!dst.exists()) src.copyTo(dst, overwrite = false)
                }
            }
        }.onFailure { FileLogger.w(TAG, "迁移旧全局记忆目录失败", it) }
    }

    // ── 记忆管理（设置页用） ──
    private val prefs = context.getSharedPreferences("aharou_memory_prefs", Context.MODE_PRIVATE)

    /** 默认启用记忆：关闭后提示词不再注入核心档案与每日日志。 */
    fun isMemoryEnabled(): Boolean = prefs.getBoolean("default_enabled", true)

    fun setMemoryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("default_enabled", enabled).apply()
    }

    data class MemoryFileInfo(val name: String, val sizeBytes: Long, val modifiedAt: Long)

    @Serializable
    data class FactRecord(
        @SerialName("t") val at: Long = 0L,
        @SerialName("src") val source: String = "",
        val text: String,
    )

    /** 列出记忆目录下全部文件（按修改时间倒序）。 */
    fun listFiles(): List<MemoryFileInfo> =
        (dir.listFiles() ?: emptyArray()).filter { it.isFile }
            .map { MemoryFileInfo(it.name, it.length(), it.lastModified()) }
            .sortedByDescending { it.modifiedAt }

    /** 读取记忆文件（拒绝路径穿越）。 */
    fun readFile(name: String): String? = synchronized(FILE_LOCK) {
        if (name.contains('/') || name.contains("..")) return null
        val target = File(dir, name)
        target.takeIf { it.exists() && it.isFile }?.let {
            runCatching { it.readText() }.getOrNull()
        }
    }

    /** 删除记忆文件（拒绝路径穿越）。 */
    fun deleteFile(name: String): Boolean = synchronized(FILE_LOCK) {
        if (name.contains('/') || name.contains("..")) return false
        val target = File(dir, name)
        runCatching { target.delete() }.getOrDefault(false).also { deleted ->
            if (deleted && cachedFacts?.path == target.absolutePath) {
                cachedFacts = null
            }
        }
    }

    fun ensureExists() {
        runCatching {
            dir.mkdirs()
            val core = File(dir, "CORE.md")
            if (!core.exists()) core.writeTextSafely(DEFAULT_CORE, TAG)
            distillLogsIfNeeded()
        }.onFailure { FileLogger.w(TAG, "ensureExists failed: ${it.message}") }
    }

    /**
     * 日志自动蒸馏：超过保留期的日文件并进月归档，再删掉零散日文件。
     *
     * 记忆目录只增不减、日文件一天一个，不处理就会一直堆下去（也会把记忆清单挤满）。
     * 规则化处理、**不调模型**：内容按文件名顺序追加进 `LOG-ARCHIVE-YYYY-MM.md`，
     * 原文一行不丢，只是把碎片合成一份；归档文件本身不参与下一轮蒸馏（靠文件名前缀排除）。
     * 一天最多跑一次，免得每次拼提示词都扫目录。
     */
    fun distillLogsIfNeeded() {
        synchronized(FILE_LOCK) {
            runCatching {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            if (prefs.getString(KEY_LAST_DISTILL, null) == today) return
            prefs.edit().putString(KEY_LAST_DISTILL, today).apply()

            val cutoff = System.currentTimeMillis() - LOG_RETENTION_DAYS * 24L * 60 * 60 * 1000
            val dayLogs = (dir.listFiles() ?: emptyArray()).filter {
                it.isFile && it.name.startsWith("LOG-") && it.name.endsWith(".md") &&
                    !it.name.startsWith("LOG-ARCHIVE-") && it.lastModified() < cutoff
            }
            if (dayLogs.isEmpty()) return

            dayLogs.groupBy { it.name.substring(4, 11) }.forEach { (month, files) ->
                val archive = File(dir, "LOG-ARCHIVE-$month.md")
                if (!archive.exists()) archive.writeTextSafely("# $month 归档\n", TAG)
                files.sortedBy { it.name }.forEach { src ->
                    val body = runCatching { src.readText() }.getOrNull() ?: return@forEach
                    archive.appendText("\n" + body.trimEnd() + "\n")
                    runCatching { src.delete() }
                }
            }
            }.onFailure { FileLogger.w(TAG, "日志蒸馏失败: ${it.message}") }
        }
    }

    fun file(name: String): File = File(dir, name)

    /** 追加一条每日日志（按天归档；返回写入的文件）。 */
    fun appendDailyLog(entry: String): File = synchronized(FILE_LOCK) {
        val now = Date()
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        val time = SimpleDateFormat("HH:mm", Locale.US).format(now)
        val target = File(dir, "LOG-$day.md")
        dir.mkdirs()
        if (!target.exists()) target.writeTextSafely("# $day 日志\n\n", TAG)
        target.appendText("- [$time] ${entry.trim()}\n")
        target
    }

    /**
     * 追加一条事实到事实库。
     *
     * @return 是否写入成功——失败以前只在日志里留一句，调用方（memory 工具）会报错「已写入」。
     */
    fun appendFact(fact: String, source: String? = null): Boolean = synchronized(FILE_LOCK) {
        runCatching {
            dir.mkdirs()
            val target = File(dir, "facts.json")
            // 外部编辑或同步替换可能保留长度和时间戳，写回前必须校验磁盘内容。
            val current = loadFactsLocked(target, allowCache = false)
            val record = FactRecord(
                at = System.currentTimeMillis(),
                source = source ?: "",
                text = fact.trim()
            )
            val next = ArrayList<FactRecord>(current.size + 1).apply {
                addAll(current)
                add(record)
            }
            val payload = factsJson.encodeToString<List<FactRecord>>(next)
            if (!writeAtomically(target, payload) && !target.writeTextSafely(payload, TAG)) {
                return@synchronized false
            }
            cachedFacts = CachedFacts(target.absolutePath, target.lastModified(), target.length(), next)
            true
        }.getOrElse {
            FileLogger.w(TAG, "appendFact failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /** 读取事实库快照（命中 mtime + length 时直接返回内存副本，免去重复反序列化）。 */
    fun readFacts(): List<FactRecord> = synchronized(FILE_LOCK) {
        runCatching {
            val target = File(dir, "facts.json")
            loadFactsLocked(target).toList()
        }.getOrElse {
            FileLogger.w(TAG, "readFacts failed: ${it.javaClass.simpleName}")
            emptyList()
        }
    }

    private fun loadFactsLocked(target: File, allowCache: Boolean = true): List<FactRecord> {
        val path = target.absolutePath
        val snap = cachedFacts?.takeIf { it.path == path }
        if (snap != null) cachedFacts = null
        if (Files.notExists(target.toPath(), NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) { "Invalid facts file" }
        val mtime = target.lastModified()
        val len = target.length()
        if (allowCache && snap != null && mtime > 0L && snap.lastModified == mtime && snap.length == len) {
            cachedFacts = snap
            return snap.items
        }
        val payload = target.readBytes().decodeToString(throwOnInvalidSequence = true)
        val parsed = factsJson.decodeFromString<List<FactRecord>>(payload)
        cachedFacts = CachedFacts(path, mtime, len, parsed)
        return parsed
    }

    private fun writeAtomically(target: File, text: String): Boolean {
        var temp: File? = null
        return try {
            val parent = target.absoluteFile.parentFile ?: return false
            if (!parent.isDirectory && !parent.mkdirs()) return false
            temp = File.createTempFile(".facts-", ".tmp", parent)
            FileOutputStream(temp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            temp?.delete()
        }
    }

    /** 追加一条心流（想法/心情的顺滑记录）；返回是否写入成功。 */
    fun appendMindstream(text: String): Boolean = synchronized(FILE_LOCK) {
        runCatching {
            dir.mkdirs()
            val line = JSONObject()
                .put("t", System.currentTimeMillis())
                .put("text", text.trim())
            File(dir, "mindstream.jsonl").appendText(line.toString() + "\n")
            true
        }.getOrElse {
            FileLogger.w(TAG, "appendMindstream failed: ${it.message}")
            false
        }
    }

    /** 读某天日志（默认今天）。 */
    fun dailyLog(day: String? = null): String? {
        val target = File(
            dir,
            "LOG-${day ?: SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}.md"
        )
        return target.takeIf { it.exists() }?.readText()
    }

    /** 读核心档案（CORE.md）。 */
    fun readCore(): String? = File(dir, "CORE.md").takeIf { it.exists() }?.readText()

    /** 读全局记忆（GLOBAL.md）。 */
    fun readGlobal(): String? = File(dir, "GLOBAL.md").takeIf { it.exists() }?.readText()

    /**
     * 把一段内容写进 GLOBAL.md：同名前缀的旧段先删掉，**合并成一段，不是越积越多**。
     *
     * 蒸馏每次都产出一份完整要点。若只追加，GLOBAL.md 会一段段堆上去、内容大半重合，
     * 迟早把提示词撑爆。所以这里做 upsert：删掉所有以 [marker] 开头的段（连同其正文），
     * 再把新段追到末尾。
     *
     * 边界仍然很清楚：只动自己那一段，其余内容一字不动（上一轮要点也在被删的旧段里，
     * 但已由调用方先回嘿给模型合并过了）。写前备一份 `GLOBAL.md.bak-<yyyy-MM-dd>`（当天已存在则不覆盖）。
     */
    fun upsertGlobalSection(marker: String, title: String, body: String): Boolean = synchronized(FILE_LOCK) {
        runCatching {
            dir.mkdirs()
            val target = File(dir, "GLOBAL.md")
            val existing = if (target.exists()) target.readText() else ""
            if (target.exists()) {
                val bak = File(dir, "GLOBAL.md.bak-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}")
                if (!bak.exists()) target.copyTo(bak, overwrite = false)
            }
            val merged = removeSections(existing, marker).trimEnd() +
                "\n\n## " + title + "\n\n" + body.trim() + "\n"
            target.writeText(merged)
            true
        }.getOrElse {
            FileLogger.w(TAG, "upsertGlobalSection failed: ${it.message}")
            false
        }
    }

    /**
     * 只删掉 GLOBAL.md 里以 [marker] 开头的段，其余内容一字不动。
     *
     * 用于「旧蒸馏散文段已拆成条目」后的收尾：不删的话同一批内容会在提示词里注入两遍。
     * 返回是否真的删掉了东西（没有该段时 false，调用方据此决定要不要打日志）。
     */
    fun removeGlobalSection(marker: String): Boolean = synchronized(FILE_LOCK) {
        runCatching {
            val target = File(dir, "GLOBAL.md")
            if (!target.exists()) return@runCatching false
            val existing = target.readText()
            val merged = removeSections(existing, marker).trimEnd()
            if (merged == existing.trimEnd()) return@runCatching false
            val bak = File(dir, "GLOBAL.md.bak-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}")
            if (!bak.exists()) target.copyTo(bak, overwrite = false)
            target.writeTextSafely(if (merged.isEmpty()) "" else "$merged\n", TAG)
            true
        }.getOrElse {
            FileLogger.w(TAG, "removeGlobalSection failed: ${it.message}")
            false
        }
    }

    /** 删掉所有以 [marker] 开头的 Markdown 段（含其正文，直到下一个同级 `## ` 标题）。 */
    private fun removeSections(text: String, marker: String): String {
        val out = mutableListOf<String>()
        var skipping = false
        for (line in text.split("\n")) {
            if (line.startsWith("## ")) skipping = line.startsWith(marker)
            if (!skipping) out.add(line)
        }
        return out.joinToString("\n")
    }

    /** 上次 AI 蒸馏时间（毫秒）；从未蒸馏过返回 0。 */
    fun lastDistillAt(): Long = prefs.getLong(KEY_LAST_DISTILL_AT, 0L)

    fun markDistilled(at: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_DISTILL_AT, at).apply()
    }

    /** 待蒸馏素材：超过 [distillSince] 之后有改动的日志与归档文件的内容（最新在前）。 */
    fun collectDistillSource(since: Long, maxChars: Int): String {
        val logs = (dir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.startsWith("LOG-") && it.name.endsWith(".md") }
            .filter { it.lastModified() > since }
            .sortedByDescending { it.name }
        if (logs.isEmpty()) return ""
        val sb = StringBuilder()
        for (f in logs) {
            if (sb.length >= maxChars) break
            val body = runCatching { f.readText() }.getOrNull() ?: continue
            sb.append("\n### ").append(f.name.removeSuffix(".md")).append('\n')
            val room = maxChars - sb.length
            sb.append(if (body.length <= room) body else body.take(room))
        }
        return sb.toString()
    }

    /** 覆盖写核心档案（CORE.md）。 */
    fun writeCore(text: String) {
        synchronized(FILE_LOCK) {
            runCatching {
                dir.mkdirs()
                File(dir, "CORE.md").writeTextSafely(text, TAG)
            }.onFailure { FileLogger.w(TAG, "writeCore failed: ${it.message}") }
        }
    }

    /**
     * 组装稳定核心档案段（CORE + GLOBAL），留在 system prompt 中以保持前缀缓存稳定。
     * 今日日志尾巴由 [buildDailyLogTailSection] 单独提供，挂到当轮 user 消息前缀，避免每次写入日志打碎 system 缓存。
     */
    fun buildStablePromptSection(): String? {
        if (!isMemoryEnabled()) return null
        ensureExists()
        val sb = StringBuilder()
        val core = File(dir, "CORE.md").takeIf { it.exists() }?.readText()?.trim()?.let(::sanitizeForPrompt)?.let(::capArchive)
        if (!core.isNullOrEmpty()) sb.append("### 核心档案\n").append(core).append("\n")
        val global = File(dir, "GLOBAL.md").takeIf { it.exists() }?.readText()?.trim()?.let(::sanitizeForPrompt)?.let(::capArchive)
        if (!global.isNullOrEmpty()) sb.append("\n### 全局记忆\n").append(global).append("\n")
        if (sb.isEmpty()) return null
        return "## 记忆（持久，跨会话；更新用 memory 工具或直接读写 ~/.aharou/memory/）\n" + sb
    }

    /** 今日日志尾巴（高频变化）：供当轮末尾 user 消息前缀注入，避免每记一条日志就失效整个 system 前缀缓存。 */
    fun buildDailyLogTailSection(): String? {
        if (!isMemoryEnabled()) return null
        ensureExists()
        val log = runCatching { dailyLog() }.getOrNull()?.trim()?.let(::sanitizeForPrompt) ?: return null
        if (log.isEmpty()) return null
        val tail = if (log.length <= MAX_LOG_TAIL_CHARS) log else "…" + log.takeLast(MAX_LOG_TAIL_CHARS)
        return "### 今天日志\n$tail"
    }

    /**
     * 组装注入系统提示词的记忆段：核心档案 + 全局记忆 + 今天日志的尾巴（兼容既有调用方）。
     * 全部为空时返回 null（不注入任何东西）。
     */
    fun buildPromptSection(): String? {
        val stable = buildStablePromptSection()
        val today = buildDailyLogTailSection()
        return when {
            stable != null && today != null -> "$stable\n$today\n"
            stable != null -> stable
            today != null -> "## 记忆（持久，跨会话；更新用 memory 工具或直接读写 ~/.aharou/memory/）\n\n$today\n"
            else -> null
        }
    }

    /**
     * 档案段超长时保留头尾，并明确告知被截断以及「禁止基于本内容整份覆盖」。
     *
     * `memory(action="core", content=…)` 是整份覆盖写：模型若拿截断后的头尾当全文改写，中间那段就
     * 静默没了。所以说明里必须写成硬约束——先 read 取全文再改，而不是顺口提一句「可以取全文」。
     */
    private fun capArchive(text: String): String {
        if (text.length <= MAX_ARCHIVE_CHARS) return text
        val half = MAX_ARCHIVE_CHARS / 2
        val headEnd = headCutAt(text, half)
        val tailStart = tailCutAt(text, text.length - (MAX_ARCHIVE_CHARS - half))
        return text.take(headEnd) +
            "\n…（内容过长已截断：修改前必须先 memory read 取全文，禁止基于本截断内容整份覆盖）\n" +
            text.substring(tailStart)
    }

    /**
     * 头段切点：不把 UTF-16 代理对劈成两半。
     *
     * 切点处的字符是低代理位，说明它前面那个高代理位已经被 take 留下、自己却被丢掉了，
     * 于是一个 emoji 之类会变成半个无效字符；往前收一位，两个半字都不要。
     */
    private fun headCutAt(text: String, index: Int): Int =
        if (index in 1 until text.length && Character.isLowSurrogate(text[index])) index - 1 else index

    /** 尾段起点：同理——起点落在低代理位就往后让一位，否则段首会多出半个字符。 */
    private fun tailCutAt(text: String, index: Int): Int =
        if (index in 0 until text.length && Character.isLowSurrogate(text[index])) index + 1 else index

    /**
     * 注入前消毒 + 掩码。
     *
     * 核心档案（CORE / GLOBAL / 今日日志）最常写凭据与服务器信息，跟普通条目一样不能原文
     * 发给模型；但文件本身一字不改，`memory(action=core)` 与 `readCore()` 仍拿到真值。
     */
    private fun sanitizeForPrompt(text: String): String =
        SecretMasker.mask(TextSanitizer.sanitize(text))
}
