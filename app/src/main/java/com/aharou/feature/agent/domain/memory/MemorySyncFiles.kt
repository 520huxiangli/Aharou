package com.aharou.feature.agent.domain.memory

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.UUID

internal data class MemorySyncFile(val bytes: ByteArray, val hash: String)

internal class MemorySyncFiles(appFilesDir: File? = null) {
    // Android 可能用别名挂载应用数据目录。只信任系统提供的 filesDir 之前的路径，
    // filesDir 自身和下级仍逐层检查，外部工作区则从文件系统根开始。
    private val filesRoot = appFilesDir?.toPath()?.toAbsolutePath()?.normalize()

    fun checked(root: File, relative: String = ""): File {
        val base = root.toPath().toAbsolutePath().normalize()
        require(!File(relative).isAbsolute && '\\' !in relative) { "unsafe_path" }
        require(relative.split('/').none { it == ".." || it == "." }) { "unsafe_path" }
        val path = base.resolve(relative).normalize()
        require(path.startsWith(base)) { "unsafe_path" }
        val start = filesRoot?.takeIf { path.startsWith(it) } ?: requireNotNull(path.root)
        var ancestor = start
        for (depth in start.nameCount..path.nameCount) {
            if (depth > start.nameCount) ancestor = ancestor.resolve(path.getName(depth - 1))
            if (Files.isSymbolicLink(ancestor)) throw IOException("symbolic_link")
            if (ancestor != path && Files.exists(ancestor, NOFOLLOW_LINKS) &&
                !Files.isDirectory(ancestor, NOFOLLOW_LINKS)
            ) throw IOException("invalid_parent")
        }
        return path.toFile()
    }

    fun directory(root: File): File {
        checked(root)
        Files.createDirectories(root.toPath())
        checked(root)
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) throw IOException("invalid_directory")
        return root
    }

    fun present(file: File): Boolean {
        checked(file)
        return Files.exists(file.toPath(), NOFOLLOW_LINKS)
    }

    fun fingerprint(file: File): String? {
        checked(file)
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return null
        return streamDigest(file)
    }

    private fun streamDigest(file: File, output: FileOutputStream? = null): String {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("invalid_file")
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
            }
        }
        checked(file)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun read(file: File): MemorySyncFile? {
        checked(file)
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("invalid_file")
        val bytes = Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { it.readBytes() }
        checked(file)
        return MemorySyncFile(bytes, hash(bytes))
    }

    fun snapshot(root: File): Map<String, MemorySyncFile> {
        checked(root)
        if (!present(root)) return emptyMap()
        val result = linkedMapOf<String, MemorySyncFile>()
        fun visit(dir: File, prefix: String) {
            checked(root, prefix.trimEnd('/'))
            val children = dir.listFiles() ?: throw IOException("unreadable_directory")
            children.sortedBy { it.name }.forEach { child ->
                if (ignored(child.name)) return@forEach
                val relative = prefix + child.name
                checked(root, relative)
                when {
                    Files.isDirectory(child.toPath(), NOFOLLOW_LINKS) -> visit(child, "$relative/")
                    isMemoryFile(child.name) -> result[relative] = read(child) ?: throw IOException("file_changed")
                }
            }
        }
        visit(root, "")
        return result
    }

    fun archive(root: File, relative: String, version: MemorySyncFile?): File {
        val path = "$relative.${version?.hash ?: "deleted"}.snapshot"
        val target = checked(root, path)
        val bytes = version?.bytes ?: byteArrayOf()
        val existing = read(target)
        if (existing == null) atomicWrite(target, bytes)
        if (read(target)?.hash != hash(bytes)) throw IOException("archive_failed")
        return target
    }

    fun replace(
        target: File,
        expected: String?,
        replacement: MemorySyncFile?,
        archiveRoot: File,
        archivePath: String,
    ) = synchronized(MemoryFileStorage.lock) {
        val previous = read(target)
        if (previous?.hash != expected) throw IOException("file_changed")
        if (previous?.hash == replacement?.hash) return@synchronized
        if (previous != null) archive(archiveRoot, archivePath, previous)
        if (read(target)?.hash != expected) throw IOException("file_changed")
        if (replacement == null) {
            checked(target)
            Files.delete(target.toPath())
        } else {
            atomicWrite(target, replacement.bytes) {
                if (read(target)?.hash != expected) throw IOException("file_changed")
            }
        }
        if (read(target)?.hash != replacement?.hash) throw IOException("file_changed")
    }

    enum class Publication { KEPT, UNCHANGED, WRITTEN }

    fun publishIfUnchanged(target: File, expected: String?, replacement: MemorySyncFile): Publication =
        publishIfUnchanged(target, expected, replacement.hash) { it.write(replacement.bytes) }

    fun copyIfUnchanged(target: File, expected: String?, source: File): Publication {
        val hash = fingerprint(source) ?: throw IOException("file_changed")
        return publishIfUnchanged(target, expected, hash) { copyVerified(source, hash, it) }
    }

    private fun publishIfUnchanged(target: File, expected: String?, hash: String, write: (FileOutputStream) -> Unit): Publication =
        synchronized(MemoryFileStorage.lock) {
            val current = fingerprint(target)
            if (current != expected) return@synchronized Publication.KEPT
            if (current == hash) return@synchronized Publication.UNCHANGED
            try {
                publish(target, {
                    // 其他进程不持有本机写锁，临时文件落盘期间也可能有人更新原件。
                    if (fingerprint(target) != expected) throw LocalChange()
                }, write)
            } catch (_: LocalChange) {
                return@synchronized Publication.KEPT
            }
            MemoryFileCache.invalidate(target)
            Publication.WRITTEN
        }

    private class LocalChange : IOException()

    fun atomicWrite(target: File, bytes: ByteArray, beforeMove: () -> Unit = {}) =
        publish(target, beforeMove) { it.write(bytes) }

    fun atomicCopy(source: File, target: File, expectedHash: String) =
        publish(target, {}) { copyVerified(source, expectedHash, it) }

    private fun copyVerified(source: File, expectedHash: String, output: FileOutputStream) {
        checked(source)
        if (streamDigest(source, output) != expectedHash) throw IOException("file_changed")
    }

    private fun publish(target: File, beforeMove: () -> Unit, write: (FileOutputStream) -> Unit) {
        checked(target)
        directory(target.parentFile ?: throw IOException("invalid_parent"))
        val temporary = checked(target.parentFile, ".sync-${UUID.randomUUID()}.tmp")
        try {
            Files.createFile(temporary.toPath())
            FileOutputStream(temporary).use { output ->
                write(output)
                output.fd.sync()
            }
            checked(target)
            checked(temporary)
            beforeMove()
            checked(target)
            Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            checked(temporary)
            Files.deleteIfExists(temporary.toPath())
        }
    }

    fun removeStaging(root: File) {
        checked(root)
        if (!present(root)) return
        fun remove(file: File) {
            checked(file)
            if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
                (file.listFiles() ?: throw IOException("unreadable_directory")).forEach(::remove)
            }
            Files.delete(file.toPath())
        }
        remove(root)
    }

    companion object {
        fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

        fun ignored(name: String): Boolean = name.startsWith('.') || name.endsWith(".tmp") ||
            name in setOf("projects", "credentials", "conflicts", "memory-sync-state", "memory-repo")

        fun isMemoryFile(name: String): Boolean = !ignored(name) &&
            (name.endsWith(".md") || name.contains(".md.bak-") ||
                name in setOf("facts.json", "mindstream.jsonl"))
    }
}
