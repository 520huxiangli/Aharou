package com.aharou.feature.agent.domain.rule

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes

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

    fun snapshot(dir: File): RuleSnapshot {
        val main = activeFile(dir)
        return RuleSnapshot(main, (listOfNotNull(main) + fragments(dir)).associateWith { it.readBytes() })
    }

    fun backup(dir: File, original: RuleSnapshot): File {
        val parent = File(dir, ".aharou/rules-backup")
        Files.createDirectories(parent.toPath())
        var stamp = System.currentTimeMillis()
        while (File(parent, stamp.toString()).exists()) stamp++
        val root = File(parent, stamp.toString())
        Files.createDirectory(root.toPath())
        original.files.forEach { (file, bytes) ->
            val copy = File(root, file.relativeTo(dir).path)
            Files.createDirectories(copy.parentFile!!.toPath())
            copy.writeBytes(bytes)
        }
        return root
    }

    private fun verify(file: File, expected: ByteArray?) {
        val matches = if (expected == null) Files.notExists(file.toPath(), NOFOLLOW_LINKS)
        else file.readBytes().contentEquals(expected)
        if (!matches) throw IOException("Rule changed: $file")
    }

    private fun replace(file: File, expected: ByteArray?, content: ByteArray?) {
        if (content == null) {
            verify(file, expected)
            Files.delete(file.toPath())
            return
        }
        val parent = file.absoluteFile.parentFile!!
        Files.createDirectories(parent.toPath())
        val temporary = File.createTempFile(".rule-", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content)
                output.fd.sync()
            }
            verify(file, expected)
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    // 先写新文件再删旧文件；回滚只撤销仍是本次落盘结果的文件，不能覆盖外部编辑。
    fun applyChanges(before: Map<File, ByteArray>, after: Map<File, ByteArray>, validate: () -> Unit = {}) {
        val applied = mutableListOf<File>()
        try {
            for (file in after.keys + before.keys) {
                val old = before[file]
                val new = after[file]
                if (old != null && new != null && old.contentEquals(new)) continue
                replace(file, old, new)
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
            else -> mapOf(previous to previous.readBytes())
        }
        applyChanges(before, mapOf(file to content.toByteArray()))
    }
}
