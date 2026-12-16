package com.aharou.feature.backup.data

import com.aharou.core.util.FileLogger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

internal class BackupRestoreChanges(val directory: File) {
    private val undo = ArrayList<suspend () -> Unit>()
    private val createdDirectories = LinkedHashMap<File, Change>()
    private val refresh = ArrayList<suspend () -> Unit>()
    private val manifest = File(directory, "rollback.jsonl")
    private val written = HashMap<File, Change>()

    @Serializable
    private data class Change(
        val target: String,
        val original: String?,
        val before: FileStamp?,
        val expected: FileStamp?,
        val directoryKey: String?,
        val previous: FileStamp? = null,
        val restored: FileStamp? = null
    )

    fun afterRollback(action: suspend () -> Unit) { refresh.add(action) }

    private fun note(change: Change) {
        val json = Json.encodeToString(Change.serializer(), change)
        FileOutputStream(manifest, true).use { output ->
            output.write((json + "\n").toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
    }

    fun markCommitted() {
        if (manifest.exists()) Files.move(manifest.toPath(), File(directory, "committed").toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    var rollbackFailed: Boolean = false
        private set

    fun record(action: suspend () -> Unit) { undo.add(action) }

    suspend fun rollback(cause: Throwable) = withContext(NonCancellable) {
        undo.asReversed().forEach { action ->
            try { action() } catch (failure: Throwable) {
                rollbackFailed = true
                cause.addSuppressed(failure)
            }
        }
        createdDirectories.values.toList().asReversed().forEach { change ->
            try { revert(change) } catch (failure: Throwable) {
                rollbackFailed = true
                cause.addSuppressed(failure)
            }
        }
        if (cause.suppressed.isNotEmpty()) rollbackFailed = true
        refresh.forEach { action ->
            try { action() } catch (failure: Throwable) {
                rollbackFailed = true
                cause.addSuppressed(failure)
            }
        }
    }

    private fun checkedTarget(target: File): File {
        val rawRoot = requireNotNull(directory.parentFile).absoluteFile.toPath().normalize()
        val canonicalRoot = rawRoot.toFile().canonicalFile.toPath()
        val candidate = target.absoluteFile.toPath().normalize()
        val root = when {
            candidate.startsWith(rawRoot) -> rawRoot
            candidate.startsWith(canonicalRoot) -> canonicalRoot
            else -> throw IOException("Restore target outside application data")
        }
        var path = candidate
        while (path != root) {
            if (Files.isSymbolicLink(path)) throw IOException("Restore target contains a symbolic link")
            path = requireNotNull(path.parent)
        }
        return canonicalRoot.resolve(root.relativize(candidate)).toFile()
    }

    fun checkTarget(target: File) { checkedTarget(target) }

    fun ensureDirectory(directory: File) {
        val target = checkedTarget(directory)
        if (target.isDirectory) return
        if (target.exists()) throw IOException("Restore directory conflicts with a file")
        target.parentFile?.let { ensureDirectory(it) }
        if (!target.mkdir()) throw IOException("Cannot create restore directory")
        val identity = Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()
        val change = Change(target.path, null, null, null, identity?.toString())
        createdDirectories[target] = change
        note(change)
    }

    suspend fun write(target: File, input: InputStream) {
        currentCoroutineContext().ensureActive()
        val boundary = requireNotNull(directory.parentFile).canonicalFile.toPath()
        val canonical = checkedTarget(target)
        if (canonical.toPath() == boundary) throw IOException("Restore target is application data root")
        val parent = requireNotNull(canonical.parentFile)
        ensureDirectory(parent)
        if (canonical.exists() && !canonical.isFile) throw IOException("Restore target is not a file")
        val prior = written[canonical]
        val before = stampOrNull(canonical)
        if (prior != null && before != prior.expected) throw IOException("Restore target changed between writes")
        val old = if (prior == null && before != null) File.createTempFile("old-", ".tmp", directory).also {
            Files.copy(canonical.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
        } else null
        val pending = File.createTempFile(".backup-restore-", ".tmp", parent)
        try {
            FileOutputStream(pending).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.fd.sync()
            }
            if (canonical.isFile) {
                val permissions = Files.getPosixFilePermissions(canonical.toPath())
                Files.setPosixFilePermissions(pending.toPath(), permissions)
            }
            val expected = requireNotNull(stampOrNull(pending))
            val change = prior?.copy(expected = expected, previous = prior.expected)
                ?: Change(canonical.path, old?.name, before, expected, null)
            withContext(NonCancellable) {
                // 原子改名保留临时文件的身份。先持久化本次及上次指纹，才能区分改名前后两种中断。
                note(change)
                if (stampOrNull(checkedTarget(canonical)) != before) throw IOException("Restore target changed concurrently")
                Files.move(pending.toPath(), canonical.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                written[canonical] = change
                if (prior == null) record { revert(written.getValue(canonical)) }
            }
        } finally { pending.delete() }
        currentCoroutineContext().ensureActive()
    }

    suspend fun write(target: File, source: File) = FileInputStream(source).use { write(target, it) }

    @Serializable
    private data class FileStamp(
        val digest: String, val identity: String?, val modified: String, val permissions: String
    )

    private fun stampOrNull(file: File): FileStamp? {
        val path = file.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw IOException("Restore target is not a regular file")
        return FileStamp(
            digestOrNull(file) ?: throw IOException("Restore target disappeared"),
            attributes.fileKey()?.toString(), attributes.lastModifiedTime().toString(),
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path, NOFOLLOW_LINKS))
        )
    }

    private fun revert(change: Change) {
        val target = checkedTarget(File(change.target))
        if (target == directory.parentFile?.canonicalFile) throw IOException("Invalid rollback target")
        val path = target.toPath()
        if (change.expected == null) {
            require(change.directoryKey != null && change.original == null && change.before == null)
            if (Files.notExists(path, NOFOLLOW_LINKS)) return
            val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || change.directoryKey != attributes.fileKey()?.toString()) {
                throw IOException("Restore directory rollback conflict")
            }
            Files.delete(path)
            return
        }
        require(change.directoryKey == null && (change.original == null) == (change.before == null))
        val current = stampOrNull(target)
        if (current == change.before || (current != null && current == change.restored)) return
        if (current == null || (current != change.expected && current != change.previous)) {
            throw IOException("Restore rollback conflict; original retained")
        }
        if (change.original == null) {
            Files.delete(path)
            return
        }
        val name = change.original
        require(name.startsWith("old-") && name.endsWith(".tmp") && File(name).name == name)
        val old = File(directory, name)
        if (!Files.isRegularFile(old.toPath(), NOFOLLOW_LINKS)) throw IOException("Missing rollback snapshot")
        val rollback = File.createTempFile(".backup-rollback-", ".tmp", target.parentFile)
        try {
            Files.copy(old.toPath(), rollback.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            val restored = requireNotNull(stampOrNull(rollback))
            val before = requireNotNull(change.before)
            if (restored.digest != before.digest || restored.permissions != before.permissions) {
                throw IOException("Damaged rollback snapshot")
            }
            // 还原副本有新文件身份。提前记下它，重启时可跳过已还原的目标，仍保留其他冲突的底稿。
            note(change.copy(restored = restored))
            if (stampOrNull(checkedTarget(target)) != current) throw IOException("Restore target changed during rollback")
            Files.move(rollback.toPath(), path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { rollback.delete() }
    }

    companion object {
        private const val TAG = "BackupRestoreChanges"
        private const val STAGING_PREFIX = ".backup-restore-"

        /**
         * 扫描并补偿上次进程崩溃遗留的回滚清单（rollback.jsonl）：
         * 逆序回放文件与目录变更，把写了一半的旧文件还原并清理暂存目录，避免半成品长期污染应用目录。
         */
        fun recoverPendingRollbacks(filesDir: File) {
            val dirs = filesDir.listFiles { f -> f.isDirectory && f.name.startsWith(STAGING_PREFIX) } ?: return
            for (dir in dirs) {
                if (Files.isSymbolicLink(dir.toPath())) continue
                val changes = BackupRestoreChanges(dir)
                val manifest = changes.manifest
                if (Files.notExists(manifest.toPath(), NOFOLLOW_LINKS)) {
                    runCatching { dir.deleteRecursively() }
                    continue
                }
                if (!Files.isRegularFile(manifest.toPath(), NOFOLLOW_LINKS)) continue
                // 旧版清单没有发布指纹，残缺清单可能漏掉同一文件的最后一次写入。两种都不能猜测回放。
                val latest = try {
                    manifest.useLines { lines ->
                        lines.filter { it.isNotBlank() }.map { Json.decodeFromString(Change.serializer(), it) }
                            .associateBy { it.target }.also { require(it.isNotEmpty()) }
                    }
                } catch (failure: Exception) {
                    FileLogger.w(TAG, "读取残留回滚清单失败：${manifest.path}", failure)
                    continue
                }
                var allOk = true
                for (change in latest.values.toList().asReversed()) {
                    runCatching { changes.revert(change) }.onFailure {
                        allOk = false
                        FileLogger.w(TAG, "恢复残留变更失败：${dir.name}", it)
                    }
                }
                if (allOk) {
                    runCatching { dir.deleteRecursively() }
                    FileLogger.i(TAG, "已完成崩溃残留回滚补偿并清理：${dir.name}")
                }
            }
        }

        fun digestOrNull(file: File): String? {
            if (!file.exists()) return null
            if (!file.isFile) throw IOException("Restore target is not a regular file")
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
