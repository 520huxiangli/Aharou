package com.aharou.feature.agent.domain.memory

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级共享的记忆文件解析缓存。
 *
 * [ProjectMemorySource] 每次按 `projectRoot` 动态新建实例，缓存必须挂在进程级单例上，
 * 否则每次会话调用 `listMemories()` 仍要对全库上千个 `.md` 反复做全文 I/O、YAML 解析与 SHA-256。
 */
internal object MemoryFileCache {
    /**
     * 条目切词缓存：按字段分开保存，供 `relevanceScore` / `searchMemories` / `documentFrequencies`
     * 直接复用，避免每次检索对全库上千条记忆反复跑正则与 CJK bigram 切词。
     */
    internal data class TermIndex(
        val keywordTerms: Set<String>,
        val nameTerms: Set<String>,
        val descriptionTerms: Set<String>,
        val contentTerms: Set<String>,
        val metadataTerms: Set<String>,
        val allTerms: Set<String>,
    )

    private data class Entry(
        val dirPath: String,
        val lastModified: Long,
        val length: Long,
        val scope: MemoryScope,
        val memory: Memory,
        @Volatile var termIndex: TermIndex? = null,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val versionTermIndexes = ConcurrentHashMap<String, TermIndex>()
    private val invalidations = AtomicLong()
    internal val revision: Long get() = invalidations.get()

    fun listMemories(dir: File, scope: MemoryScope): List<Memory> {
        val dirKey = dir.absolutePath
        if (!dir.exists()) {
            pruneDirectory(dirKey, emptySet())
            return emptyList()
        }
        val files = dir.listFiles { file ->
            file.isFile && file.extension == "md" && !isSoulFile(file)
        } ?: return emptyList()

        val activeKeys = HashSet<String>(files.size * 2)
        val result = ArrayList<Memory>(files.size)
        for (file in files) {
            val pathKey = file.absolutePath
            activeKeys += pathKey
            val mtime = file.lastModified()
            val size = file.length()
            val cached = entries[pathKey]
            if (cached != null && mtime > 0L &&
                cached.lastModified == mtime && cached.length == size && cached.scope == scope
            ) {
                result += cached.memory
                continue
            }
            val parsed = MemoryParser.parse(file, scope)
            if (parsed != null) {
                entries[pathKey] = Entry(dirKey, file.lastModified(), file.length(), scope, parsed)
                result += parsed
            } else {
                entries.remove(pathKey)
            }
        }
        pruneDirectory(dirKey, activeKeys)
        result.sortBy { it.name.lowercase() }
        return result
    }

    /**
     * 惰性获取条目的切词索引：优先挂在同路径同版本的缓存 [Entry] 上，内存构造或未入表条目
     * 再按非空 `version` 命中弱界缓存，保证条目改写后版本号变化自动失效、不会命中旧词集。
     */
    fun termIndexOf(memory: Memory, compute: (Memory) -> TermIndex): TermIndex {
        val pathKey = memory.file?.absolutePath
        if (pathKey != null) {
            val cached = entries[pathKey]
            if (cached != null && cached.scope == memory.scope &&
                cached.memory.version.isNotEmpty() && cached.memory.version == memory.version
            ) {
                cached.termIndex?.let { return it }
                val built = compute(memory)
                cached.termIndex = built
                return built
            }
        }
        val version = memory.version
        if (version.isEmpty()) return compute(memory)
        val cacheKey = "${memory.scope.name}:${memory.name.lowercase()}:$version"
        versionTermIndexes[cacheKey]?.let { return it }
        if (versionTermIndexes.size >= MAX_VERSION_TERM_INDEXES) {
            versionTermIndexes.clear()
        }
        return compute(memory).also { versionTermIndexes[cacheKey] = it }
    }

    fun invalidate(file: File) {
        val removed = entries.remove(file.absolutePath)
        removed?.memory?.let { mem ->
            if (mem.version.isNotEmpty()) {
                versionTermIndexes.remove("${mem.scope.name}:${mem.name.lowercase()}:${mem.version}")
            }
        }
        invalidations.incrementAndGet()
    }

    private fun pruneDirectory(dirKey: String, activeKeys: Set<String>) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.value.dirPath == dirKey && item.key !in activeKeys) {
                val mem = item.value.memory
                if (mem.version.isNotEmpty()) {
                    versionTermIndexes.remove("${mem.scope.name}:${mem.name.lowercase()}:${mem.version}")
                }
                iterator.remove()
            }
        }
    }

    private const val MAX_VERSION_TERM_INDEXES = 2_048
}
