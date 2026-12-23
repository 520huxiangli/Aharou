package com.aharou.feature.agent.domain.memory

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.common.Frontmatter
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal object MemoryFileStorage {
    val lock = Any()

    /**
     * 内容版本：全文的 SHA-256 取前 12 位十六进制。
     *
     * 用内容哈希而不是 mtime / 递增号：版本不落盘、不加数据库字段，老条目天然就有版本；
     * 内容没变版本就不变，跨设备同步、拷贝、重写同样的正文都不会产生假冲突。
     */
    fun versionOf(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .take(6)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /**
     * 乐观锁校验。返回 null 表示放行。
     *
     * [expectedVersion] 三种语义：null=不校验（后台刚读过、或人在设置页手工保存）；
     * [MemorySource.VERSION_NEW]=要求文件**不存在**；其它=必须与当前版本相等。
     */
    fun conflictOf(
        name: String,
        expectedVersion: String?,
        currentText: String?
    ): MemoryWriteResult.VersionConflict? {
        if (expectedVersion == null) return null
        val currentVersion = currentText?.let(::versionOf)
        if (expectedVersion == MemorySource.VERSION_NEW) {
            return currentVersion?.let {
                MemoryWriteResult.VersionConflict(name, it, bodyOf(currentText))
            }
        }
        if (currentVersion == null) {
            return MemoryWriteResult.VersionConflict(name, "", "", missing = true)
        }
        if (currentVersion != expectedVersion) {
            return MemoryWriteResult.VersionConflict(name, currentVersion, bodyOf(currentText))
        }
        return null
    }

    /** 记忆文件里的正文（剥掉 frontmatter）：冲突时回给模型的就是它能直接合并的那部分。 */
    private fun bodyOf(text: String?): String {
        if (text == null) return ""
        val body = runCatching {
            Frontmatter.splitAndParse(text, "MemoryFileStorage", "解析记忆失败").second
        }.getOrNull() ?: return text.trim()
        return body.trim()
    }

    /**
     * 写盘。给了 [expectedVersion] 时先在同一把锁内校验版本，不一致就不写。
     *
     * 归档、恢复归档这类「内容原样搬运」的写入不传版本，走无条件分支。
     */
    fun write(file: File, content: String, expectedVersion: String? = null): Boolean = synchronized(lock) {
        if (Files.isSymbolicLink(file.toPath()) || isSoulFile(file)) return@synchronized false
        if (expectedVersion != null) {
            val current = runCatching { if (file.isFile) file.readText() else null }.getOrNull()
            if (conflictOf(file.nameWithoutExtension, expectedVersion, current) != null) {
                FileLogger.w("MemoryFileStorage", "记忆写入被版本校验拦下: ${file.name}")
                return@synchronized false
            }
        }
        var temporary: File? = null
        try {
            val parent = file.absoluteFile.parentFile ?: return@synchronized false
            if (!parent.isDirectory && !parent.mkdirs()) return@synchronized false
            if (file.exists() && !file.isFile) return@synchronized false
            temporary = File.createTempFile(".memory-", ".tmp", parent)
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // 秒级精度文件系统下同秒内重写且字节数巧合相等时 mtime/length 不变，写盘后主动失效避免命中旧缓存
            MemoryFileCache.invalidate(file)
            true
        } catch (e: Exception) {
            FileLogger.w("MemoryFileStorage", "记忆写入失败: ${file.name}", e)
            false
        } finally {
            temporary?.delete()
        }
    }

    fun merge(
        group: List<Memory>, name: String, description: String, content: String, type: MemoryType? = null
    ): Boolean = synchronized(lock) {
        if (type == MemoryType.DIGEST || group.size < 2 ||
            group.any { it.pending || it.file == null || it.type == MemoryType.DIGEST }
        ) return@synchronized false
        val first = group.first()
        if (group.any { it.scope != first.scope || it.type != first.type || it.expiresAt != first.expiresAt }) {
            return@synchronized false
        }
        val root = first.file?.parentFile ?: return@synchronized false
        val files = group.map { it.file!! }
        if (files.any { isSoulFile(it) }) return@synchronized false
        if (files.any { it.parentFile != root } || files.distinct().size != files.size) return@synchronized false
        // 组员在读取后是否被改过：重新解析（含版本）与调用方手里的比对，不一致就整簇放弃。
        if (group.any { MemoryParser.parse(it.file!!, it.scope) != it }) return@synchronized false
        val target = MemorySource.writableTarget(root, name, first.scope) ?: return@synchronized false
        if (target.exists() && target !in files) return@synchronized false
        for (member in group) {
            if (MemorySource.archiveFile(root, member.file!!, member.name, member.version) == null) return@synchronized false
        }
        val payload = MemoryParser.format(
            name,
            description,
            content,
            type ?: first.type,
            group.flatMap { it.keywords }.distinct(),
            first.expiresAt,
            avoid = group.any { it.avoid }
        )
        if (!write(target, payload)) return@synchronized false
        var deleted = true
        files.filterNot { it == target }.forEach {
            if (!it.delete()) deleted = false else MemoryFileCache.invalidate(it)
        }
        deleted
    }

    private val syncMarker = MemoryConflictSide.trailingMarker

    private fun remoteArchive(file: File) =
        File(File(file.parentFile, MemorySource.ARCHIVE_DIR), "remote-${file.name}")

    private fun File.isLinkedArchive() =
        Files.isSymbolicLink(parentFile!!.toPath()) || Files.isSymbolicLink(toPath())

    fun readRemoteConflict(local: Memory): Memory? {
        val file = local.file ?: return null
        if (!isLocalSideConflict(local)) return null
        val archive = remoteArchive(file)
        if (archive.isLinkedArchive()) return null
        val remote = MemoryParser.parse(archive, local.scope) ?: return null
        return remote.copy(description = remote.description.replace(syncMarker, ""))
    }

    fun resolveRemoteConflict(local: Memory, preview: Memory?, useRemote: Boolean): MemoryWriteResult =
        synchronized(lock) {
            val file = local.file ?: return@synchronized MemoryWriteResult.Failure("SAVE_FAILED", "记忆文件不可用")
            val root = file.parentFile ?: return@synchronized MemoryWriteResult.Failure("SAVE_FAILED", "记忆目录不可用")
            val archive = remoteArchive(file)
            if (isSoulFile(file) || Files.isSymbolicLink(file.toPath()) || archive.isLinkedArchive() ||
                MemorySource.writableTarget(root, local.name, local.scope) != file
            ) return@synchronized MemoryWriteResult.Failure("PROTECTED_FILE", "记忆路径不可用")

            val current = MemoryParser.parse(file, local.scope)
            if (current == null || current.version != local.version || current.name != local.name || !isLocalSideConflict(current)) {
                return@synchronized MemoryWriteResult.VersionConflict(
                    local.name, current?.version.orEmpty(), current?.content.orEmpty(), missing = current == null
                )
            }
            // 选本机也会解除待确认；预览时没有归档、点击时刚出现，同样需要重新核对。
            val remote = readRemoteConflict(current)
            val stale = if (preview == null) {
                useRemote || archive.exists()
            } else {
                remote == null || preview.file != archive || preview.scope != local.scope || preview.version != remote.version
            }
            if (stale) {
                return@synchronized MemoryWriteResult.VersionConflict(
                    archive.name, remote?.version.orEmpty(), remote?.content.orEmpty(), missing = remote == null
                )
            }
            val chosen = if (useRemote) requireNotNull(remote) else current.copy(
                description = current.description.replace(syncMarker, "")
            )
            if (current.type == MemoryType.DIGEST && chosen.type != MemoryType.DIGEST) {
                return@synchronized MemoryWriteResult.Failure("DIGEST_PROTECTED", "上下文压缩摘要不能改成其它类型")
            }
            // 选边是整条替换；普通保存的 null 表示沿用本机值，不能拿它表达远端没有过期时间。
            val payload = MemoryParser.format(
                current.name, chosen.description, chosen.content,
                chosen.type, chosen.keywords.filterNot { it.startsWith("conflict:") }, chosen.expiresAt,
                pending = false, avoid = chosen.avoid
            )
            commit(file, payload, current)
        }

    fun save(
        root: File,
        scope: MemoryScope,
        name: String,
        description: String,
        content: String,
        type: MemoryType?,
        expiresAt: Long?,
        pending: Boolean?,
        keywords: List<String>?
    ): Boolean = saveChecked(
        root, scope, name, description, content, type, expiresAt, pending, keywords,
        expectedVersion = null
    ) == MemoryWriteResult.Success

    /**
     * 带乐观锁的保存（新建或覆盖）。
     *
     * 读当前文件、校验版本、归档旧版、写新内容全在 [lock] 内完成，中间没有任何插入点：
     * 「校验通过」与「写下去」之间别人不可能再改一次。
     */
    fun saveChecked(
        root: File,
        scope: MemoryScope,
        name: String,
        description: String,
        content: String,
        type: MemoryType?,
        expiresAt: Long?,
        pending: Boolean?,
        keywords: List<String>?,
        expectedVersion: String?,
        internalDigest: Boolean = false
    ): MemoryWriteResult = synchronized(lock) {
        try {
            if (isSoulFile(name) || isSoulFile(MemorySource.resolveMemoryFile(root, name))) {
                return@synchronized MemoryWriteResult.Failure(
                    "PROTECTED_FILE",
                    "SOUL.md 是人格文件，frontmatter 用 icon/style/lang；用记忆格式写会抹掉头像与风格。改人格请直接写文件或在设置里改"
                )
            }
            val file = MemorySource.writableTarget(root, name, scope)
                ?: return@synchronized MemoryWriteResult.Failure("PROTECTED_FILE", "记忆路径不可用")
            val currentText = if (file.isFile) file.readText() else null
            conflictOf(name, expectedVersion, currentText)?.let { return@synchronized it }
            val existing = if (currentText != null) {
                MemoryParser.parse(file, scope)?.also { parsed ->
                    if (parsed.version != MemoryFileStorage.versionOf(currentText)) {
                        return@synchronized MemoryWriteResult.VersionConflict(name, parsed.version, parsed.content)
                    }
                } ?: return@synchronized MemoryWriteResult.Failure("SAVE_FAILED", "已有记忆文件解析失败，未覆盖")
            } else {
                null
            }
            if (existing?.type == MemoryType.DIGEST ||
                (type == MemoryType.DIGEST && !(internalDigest && expectedVersion == MemorySource.VERSION_NEW))
            ) return@synchronized MemoryWriteResult.Failure("DIGEST_PROTECTED", "DIGEST_PROTECTED")
            val confirming = existing?.pending == true && pending == false
            val tags = keywords ?: existing?.keywords
            val payload = MemoryParser.format(
                existing?.name ?: MemorySource.sanitizeName(name),
                if (confirming) description.replace(syncMarker, "") else description, content,
                type ?: existing?.type,
                if (confirming) tags?.filterNot { it.startsWith("conflict:") } else tags,
                expiresAt ?: existing?.expiresAt,
                pending ?: existing?.pending ?: false,
                avoid = existing?.avoid ?: false
            )
            if (currentText == payload) return@synchronized MemoryWriteResult.Success
            commit(file, payload, existing)
        } catch (e: Exception) {
            FileLogger.w("MemoryFileStorage", "保存记忆失败: $name", e)
            MemoryWriteResult.Failure("SAVE_FAILED", "保存记忆失败: ${e.message}")
        }
    }

    private fun commit(file: File, payload: String, current: Memory?): MemoryWriteResult {
        if (current != null && MemorySource.archiveFile(file.parentFile!!, file, current.name, current.version) == null) {
            return MemoryWriteResult.Failure("SAVE_ARCHIVE_FAILED", "归档旧版记忆失败，原文未修改")
        }
        return if (write(file, payload, current?.version ?: MemorySource.VERSION_NEW)) MemoryWriteResult.Success
        else MemoryWriteResult.Failure("SAVE_WRITE_FAILED", "写入记忆文件失败，原文未修改")
    }
}
