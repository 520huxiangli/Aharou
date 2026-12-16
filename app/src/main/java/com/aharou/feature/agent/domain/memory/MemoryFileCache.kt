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
    private data class Entry(
        val dirPath: String,
        val lastModified: Long,
        val length: Long,
        val scope: MemoryScope,
        val memory: Memory,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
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

    fun invalidate(file: File) {
        entries.remove(file.absolutePath)
        invalidations.incrementAndGet()
    }

    private fun pruneDirectory(dirKey: String, activeKeys: Set<String>) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.value.dirPath == dirKey && item.key !in activeKeys) {
                iterator.remove()
            }
        }
    }
}
