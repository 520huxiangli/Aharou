package com.aharou.feature.agent.domain.rule

import com.aharou.core.util.readFileHead
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission

internal class RuleSnapshot(
    val main: File?,
    val files: Map<File, ByteArray>,
) {
    val fragments = files.keys.filter { it != main }.associateBy { it.name }

    fun text(file: File): String = files.getValue(file).toString(Charsets.UTF_8)

    fun matches(other: RuleSnapshot): Boolean = main == other.main && files.keys == other.files.keys &&
        files.all { (file, bytes) -> bytes.contentEquals(other.files.getValue(file)) }
}

internal object RuleFiles {
    const val DEFAULT_MAIN = "AGENTS.md"
    const val FRAGMENT_DIR = "rules.d"
    val mainNames = listOf(DEFAULT_MAIN, "CLAUDE.md", "rules.md")
    val fragmentPattern = Regex("[A-Za-z0-9_-]+\\.md")

    private fun isFile(file: File): Boolean = !Files.notExists(file.toPath(), NOFOLLOW_LINKS) &&
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).isRegularFile

    fun activeFile(dir: File): File? = mainNames.asSequence().map { File(dir, it) }.firstOrNull(::isFile)

    fun fragments(dir: File): List<File> {
        val folder = File(dir, FRAGMENT_DIR)
        if (Files.notExists(folder.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val children = folder.listFiles() ?: throw IOException("Cannot list $folder")
        return children.filter { it.name.endsWith(".md") && isFile(it) }.sortedBy { it.name }
    }

    // 整文件读取与写回共用字节上限，不能把注入时截断的前缀当作用户原稿。
    const val EDIT_BYTES = 4 * 1024 * 1024

    class TooLarge(val size: Long) : IOException()

    private fun readComplete(file: File, limit: Int): ByteArray {
        val size = file.length()
        if (size > limit) throw TooLarge(size)
        val bytes = readFileHead(file, size.toInt())
        if (bytes.size.toLong() != size) throw IOException("Rule changed: $file")
        return bytes
    }

    fun editableBytes(file: File): ByteArray = readComplete(file, EDIT_BYTES)

    fun editableText(file: File): String = editableBytes(file).decodeToString(throwOnInvalidSequence = true)

    fun encodedText(content: String): ByteArray = content.encodeToByteArray(throwOnInvalidSequence = true).also {
        if (it.size > EDIT_BYTES) throw TooLarge(it.size.toLong())
    }

    fun snapshot(dir: File, limit: Int = EDIT_BYTES): RuleSnapshot {
        val main = activeFile(dir)
        var remaining = limit
        val files = (listOfNotNull(main) + fragments(dir)).associateWith { file ->
            readComplete(file, remaining).also { remaining -= it.size }
        }
        return RuleSnapshot(main, files)
    }

    private class BackupContent(private val bytes: ByteArray) {
        override fun hashCode() = bytes.contentHashCode()
        override fun equals(other: Any?) = other is BackupContent && bytes.contentEquals(other.bytes)
    }

    // 只在只读的历史备份之间共享，不链接工作文件，也不修改旧备份的权限。
    private fun reusable(file: File): Boolean = runCatching {
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS).none {
                it == PosixFilePermission.OWNER_WRITE || it == PosixFilePermission.GROUP_WRITE ||
                    it == PosixFilePermission.OTHERS_WRITE
            }
    }.getOrDefault(false)

    private fun linkBackup(copy: File, source: File): Boolean {
        if (!reusable(source)) return false
        return try {
            Files.createLink(copy.toPath(), source.toPath())
            true
        } catch (e: Exception) {
            // 外部存储可能不支持硬链接；目标若已出现则不能写穿已有链接。
            if (!Files.notExists(copy.toPath(), NOFOLLOW_LINKS)) throw e
            false
        }
    }

    fun backup(dir: File, original: RuleSnapshot, global: Boolean = false): File {
        val legacy = File(dir, ".aharou/rules-backup")
        val parent = if (global) File(dir, "rules-backup") else legacy
        // 失败重试与反复整理同一份输入时复用完整备份，旧目录只读，不迁移或清理用户文件。
        val expected = original.files.mapKeys { (file, _) -> file.relativeTo(dir).path }
        val wanted = expected.values.mapTo(hashSetOf(), ::BackupContent)
        val reusableFiles = mutableMapOf<BackupContent, File>()
        for (base in listOf(parent, legacy).distinct()) {
            for (root in base.listFiles().orEmpty()) {
                if (root.name.toLongOrNull() == null || !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) continue
                val same = runCatching {
                    if (Files.isSymbolicLink(File(root, FRAGMENT_DIR).toPath())) return@runCatching false
                    val files = snapshot(root).files
                    if (files.keys.any { Files.isSymbolicLink(it.toPath()) }) return@runCatching false
                    if (reusableFiles.size < wanted.size) {
                        files.forEach { (file, bytes) ->
                            val key = BackupContent(bytes)
                            if (key in wanted && key !in reusableFiles && reusable(file)) reusableFiles[key] = file
                        }
                    }
                    files.size == expected.size && files.all { (file, bytes) ->
                        expected[file.relativeTo(root).path]?.contentEquals(bytes) == true
                    }
                }.getOrDefault(false)
                if (same) return root
            }
        }
        Files.createDirectories(parent.toPath())
        var stamp = System.currentTimeMillis()
        while (File(parent, stamp.toString()).exists()) stamp++
        val root = File(parent, stamp.toString())
        // 只有整份备份写完才发布到时间戳目录，避免下次把半份备份认成另一版原稿。
        val staging = Files.createTempDirectory(parent.toPath(), ".rules-staging-").toFile()
        try {
            expected.forEach { (path, bytes) ->
                val copy = File(staging, path)
                Files.createDirectories(copy.parentFile!!.toPath())
                val key = BackupContent(bytes)
                val previous = reusableFiles[key]
                if (previous != null && linkBackup(copy, previous)) {
                    if (!reusable(copy)) throw IOException("Backup source changed: $previous")
                    verify(copy, bytes)
                } else {
                    writeSynced(copy, bytes)
                    if (runCatching { copy.setReadOnly() }.getOrDefault(false)) reusableFiles[key] = copy
                }
            }
            Files.move(staging.toPath(), root.toPath(), ATOMIC_MOVE)
            runCatching { FileChannel.open(parent.toPath()).use { it.force(true) } }
            return root
        } catch (error: Exception) {
            staging.deleteRecursively()
            throw error
        }
    }

    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }

    private fun verify(file: File, expected: ByteArray?) {
        val matches = if (expected == null) Files.notExists(file.toPath(), NOFOLLOW_LINKS)
        else readComplete(file, expected.size).contentEquals(expected)
        if (!matches) throw IOException("Rule changed: $file")
    }

    private fun replace(file: File, expected: ByteArray?, content: ByteArray?, beforePublish: () -> Unit = {}) {
        if (content == null) {
            beforePublish()
            verify(file, expected)
            Files.delete(file.toPath())
            return
        }
        val parent = file.absoluteFile.parentFile!!
        Files.createDirectories(parent.toPath())
        val temporary = File.createTempFile(".rule-", ".tmp", parent)
        try {
            writeSynced(temporary, content)
            beforePublish()
            if (expected == null) {
                // ATOMIC_MOVE 在目标已存在时可能覆盖；硬链接既拒绝重名，也不会暴露空文件或半份正文。
                try {
                    Files.createLink(file.toPath(), temporary.toPath())
                } catch (e: Exception) {
                    // 部分外部存储不支持硬链接；同目录移动仍不允许覆盖已有目标。
                    if (e is FileAlreadyExistsException || (e !is UnsupportedOperationException && e !is FileSystemException)) throw e
                    beforePublish()
                    Files.move(temporary.toPath(), file.toPath())
                }
            } else {
                verify(file, expected)
                Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
            runCatching { FileChannel.open(parent.toPath()).use { it.force(true) } }
        } finally {
            temporary.delete()
        }
    }

    // 先写新文件再删旧文件；回滚只撤销仍是本次落盘结果的文件，不能覆盖外部编辑。
    fun applyChanges(
        before: Map<File, ByteArray>,
        after: Map<File, ByteArray>,
        beforePublish: () -> Unit = {},
        validate: () -> Unit = {},
    ) {
        val applied = mutableListOf<File>()
        try {
            for (file in after.keys + before.keys) {
                val old = before[file]
                val new = after[file]
                if (old != null && new != null && old.contentEquals(new)) continue
                replace(file, old, new, beforePublish)
                applied.add(file)
            }
            validate()
        } catch (failure: Exception) {
            for (file in applied.asReversed()) {
                try {
                    replace(file, after[file], before[file])
                } catch (rollbackFailure: Exception) {
                    failure.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        }
    }

    fun save(file: File, content: String, previous: File? = file) {
        val before = when {
            previous == null || (previous == file && Files.notExists(file.toPath(), NOFOLLOW_LINKS)) -> emptyMap()
            else -> mapOf(previous to editableBytes(previous))
        }
        applyChanges(before, mapOf(file to encodedText(content)))
    }
}
