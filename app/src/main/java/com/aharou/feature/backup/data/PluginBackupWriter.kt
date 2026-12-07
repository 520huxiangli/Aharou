package com.aharou.feature.backup.data

import com.aharou.core.util.FileLogger
import com.aharou.feature.backup.domain.RestoreStats
import com.aharou.feature.plugin.runtime.PluginBackupArchiveService
import com.aharou.feature.workspace.domain.FileReadTooLargeException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.ByteArrayOutputStream

internal const val PLUGIN_ARCHIVE_PREFIX = "plugins/"

private const val TAG = "PluginBackupWriter"
private const val MAX_PLUGIN_TOTAL_BYTES = 32L * 1024 * 1024
private const val MAX_PLUGIN_FILE_BYTES = 8L * 1024 * 1024

/**
 * 把插件写入的暂存目录打包为 `plugins/<pluginId>/…` 区段。
 *
 * 单个文件与整批都有上限：插件数据可能是缓存或大二进制，备份不该因为某个插件把归档撑爆。
 */
internal fun writePluginSections(
    sections: List<PluginBackupArchiveService.Section>,
    pluginArchive: PluginBackupArchiveService,
    writeEntry: (String, ByteArray) -> Unit
) {
    sections.forEach { section ->
        var total = 0L
        for (relative in pluginArchive.listExportFiles(section)) {
            if (!pluginArchive.isValidSectionPath(relative)) continue
            val remaining = MAX_PLUGIN_TOTAL_BYTES - total
            if (remaining == 0L) break
            val limit = minOf(MAX_PLUGIN_FILE_BYTES, remaining)
            val bytes = try {
                pluginArchive.readExportFile(section, relative, limit)
            } catch (e: FileReadTooLargeException) {
                FileLogger.w(TAG, "跳过超过读取上限的插件文件: ${section.pluginId}/$relative (${limit}B)")
                continue
            } catch (e: Exception) {
                continue
            }
            writeEntry("$PLUGIN_ARCHIVE_PREFIX${section.pluginId}/$relative", bytes)
            total += bytes.size
        }
    }
}

/**
 * 备份还原期单个导入会话的插件暂存状态：按插件缓存在本轮已准备好的暂存目录与累计字节数，
 * 避免同一插件包含多个文件时重复清空目录，并限制单插件与单文件体积。
 */
internal class PluginRestoreTracker(
    private val pluginArchive: PluginBackupArchiveService
) {
    private val targets = HashMap<String, String?>()
    private val totals = HashMap<String, Long>()
    val importedPluginIds = LinkedHashSet<String>()

    suspend fun restoreEntry(tar: TarArchiveInputStream, entry: TarArchiveEntry) {
        val rest = entry.name.removePrefix(PLUGIN_ARCHIVE_PREFIX)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash >= rest.length - 1) return
        val pluginId = rest.substring(0, slash)
        val relative = rest.substring(slash + 1)
        if (!pluginArchive.isValidSectionPath(relative)) return
        val targetDir = if (targets.containsKey(pluginId)) {
            targets[pluginId]
        } else {
            pluginArchive.importTarget(pluginId).also { targets[pluginId] = it }
        } ?: return
        val used = totals[pluginId] ?: 0L
        val remaining = MAX_PLUGIN_TOTAL_BYTES - used
        if (remaining <= 0L || entry.size > minOf(MAX_PLUGIN_FILE_BYTES, remaining)) {
            FileLogger.w(TAG, "跳过超过还原上限的插件备份条目: $pluginId/$relative (${entry.size}B)")
            return
        }
        val limit = minOf(MAX_PLUGIN_FILE_BYTES, remaining).toInt()
        val out = ByteArrayOutputStream(minOf(entry.size.coerceAtLeast(0L), 64L * 1024L).toInt())
        val buf = ByteArray(16 * 1024)
        var readTotal = 0
        while (true) {
            val n = tar.read(buf)
            if (n < 0) break
            readTotal += n
            if (readTotal > limit) {
                FileLogger.w(TAG, "插件备份条目实际大小超过上限，跳过: $pluginId/$relative")
                return
            }
            out.write(buf, 0, n)
        }
        if (pluginArchive.writeImportFile(targetDir, relative, out.toByteArray())) {
            totals[pluginId] = used + readTotal
            importedPluginIds += pluginId
        }
    }

    suspend fun finish(stats: RestoreStats) {
        if (importedPluginIds.isEmpty()) return
        pluginArchive.finishImport(importedPluginIds, stats.toPluginJson())
    }

    fun cleanup() {
        val ids = targets.filterValues { it != null }.keys
        if (ids.isNotEmpty()) pluginArchive.cleanupImport(ids)
    }
}

private fun RestoreStats.toPluginJson(): JsonObject = buildJsonObject {
    put("providers", providers)
    put("remoteConnections", remoteConnections)
    put("remoteMounts", remoteMounts)
    put("chatSessions", chatSessions)
    put("agentMessages", agentMessages)
    put("todoItems", todoItems)
    put("mcpServers", mcpServers)
    put("globalPermissionRules", globalPermissionRules)
    put("workspaceFiles", workspaceFiles)
    put("memoryFiles", memoryFiles)
    put("projectMemoryFiles", projectMemoryFiles)
    put("appSettingsRestored", appSettingsRestored)
    put("secretsUnavailable", secretsUnavailable)
}
