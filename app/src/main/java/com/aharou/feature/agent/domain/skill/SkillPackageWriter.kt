package com.aharou.feature.agent.domain.skill

import com.aharou.core.util.FileLogger
import com.aharou.feature.workspace.domain.FileAccessProvider
import java.io.IOException
import java.util.UUID

internal object SkillPackageWriter {
    private const val TAG = "SkillPackageWriter"

    fun write(
        provider: FileAccessProvider,
        skillsRoot: String,
        name: String,
        files: Map<String, ByteArray>,
        overwrite: Boolean,
        existingDirs: Map<String, String?>
    ): SkillImportError? {
        val root = skillsRoot.trimEnd('/')
        val target = existingDirs[name.lowercase()] ?: "$root/$name"
        if (!target.startsWith("$root/") || existingDirs.values.any { it?.startsWith("$target/") == true }) {
            return SkillImportError.NAME_CONFLICT
        }

        // 扫描器会递归进入隐藏目录，暂存区和备份必须放在技能根目录之外。
        val transaction = "${root.substringBeforeLast('/', ".")}/.skill-import-${UUID.randomUUID()}"
        val dir = target.substringAfterLast('/')
        val staged = "$transaction/new/$dir"
        val backup = "$transaction/old/$dir"
        var published = false
        try {
            files.forEach { (relative, bytes) ->
                provider.writeBytes("$staged/$relative", bytes, overwrite = false)
            }
            synchronized(this) {
                val replace = provider.exists(target)
                if (replace) {
                    val current = if (overwrite) SkillParser.parse(provider, target, lang = "") else null
                    if (!current?.name.equals(name, ignoreCase = true)) return SkillImportError.NAME_CONFLICT
                    provider.mkdirs("$transaction/old")
                } else {
                    provider.mkdirs(target.substringBeforeLast('/'))
                }
                var moved = false
                try {
                    if (replace) {
                        provider.rename(target, backup)
                        moved = true
                    }
                    provider.rename(staged, target)
                    published = true
                } catch (failure: Exception) {
                    if (replace) {
                        // SFTP 可能在服务端改名成功后才断连，原目录消失时也要尝试恢复。
                        try {
                            if (!provider.exists(target)) {
                                provider.rename(backup, target)
                            } else if (moved || provider.exists(backup)) {
                                throw IOException("目标目录已被占用：$target")
                            }
                        } catch (rollback: Exception) {
                            throw IOException("技能回滚失败：$backup -> $target", failure).apply {
                                addSuppressed(rollback)
                            }
                        }
                    }
                    throw failure
                }
            }
            return null
        } finally {
            try {
                if (published) {
                    provider.deleteRecursively(transaction)
                } else {
                    // 远程 exists 失败会返回 false，未发布时只允许删除空备份目录。
                    provider.deleteRecursively("$transaction/new")
                    provider.delete("$transaction/old")
                    provider.delete(transaction)
                }
            } catch (e: Exception) {
                FileLogger.w(TAG, "清理技能暂存区失败：$transaction", e)
            }
        }
    }
}
