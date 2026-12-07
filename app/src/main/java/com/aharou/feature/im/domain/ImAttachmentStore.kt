package com.aharou.feature.im.domain

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.im.domain.model.ImAttachment
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val MAX_IM_FILES_COUNT = 200
private const val MAX_IM_FILE_AGE_MS = 7L * 24 * 60 * 60 * 1000L

internal data class ReceivedImAttachments(
    val inputs: List<AgentAttachment>,
    val failedNames: List<String>
)

/**
 * 将 IM 入站附件下载并归档到私有目录 `filesDir/aharou/im_files`，
 * 并在有附件落盘时顺带清理超过 7 天或超出最近 200 个的旧临时附件，防止长期运行堆积满磁盘。
 */
internal suspend fun materializeImAttachments(
    filesDir: File,
    channel: ImChannel,
    cfg: ImChannelConfig,
    attachments: List<ImAttachment>,
    hasAttachmentDiagnostic: () -> Boolean,
    onDiagnostic: (String, Throwable) -> Unit
): ReceivedImAttachments {
    if (attachments.isEmpty()) return ReceivedImAttachments(emptyList(), emptyList())
    val inputs = mutableListOf<AgentAttachment>()
    val failed = mutableListOf<String>()
    val dir = File(filesDir, "aharou/im_files").apply { mkdirs() }
    attachments.forEachIndexed { index, att ->
        val file = try {
            channel.downloadAttachment(cfg, att).also { currentCoroutineContext().ensureActive() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onDiagnostic("下载附件", e)
            null
        }
        val name = channel.redact(att.fileName, cfg).takeUnless { it.contains("://") }
            ?.substringBefore('?')?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.replace(Regex("[\\p{Cntrl}]"), "_")?.take(160)?.ifBlank { null } ?: "#${index + 1}"
        if (file == null || !file.isFile) {
            if (!hasAttachmentDiagnostic()) {
                onDiagnostic("接收附件", IOException("附件下载返回空或文件无效：$name"))
            }
            failed.add(name)
            return@forEachIndexed
        }
        val target = File(dir, "${System.currentTimeMillis()}-$name")
        val moved = runCatching {
            if (file.absolutePath != target.absolutePath) {
                file.copyTo(target, overwrite = true)
                file.delete()
            }
            target
        }.getOrElse { file }
        inputs.add(
            AgentAttachment(
                fileName = name,
                containerPath = moved.absolutePath,
                localPath = moved.absolutePath,
                mimeType = att.mimeType.ifBlank { "application/octet-stream" },
                sizeBytes = if (att.sizeBytes > 0) att.sizeBytes else moved.length(),
                isImage = att.kind == ImAttachment.Kind.IMAGE || att.mimeType.startsWith("image/")
            )
        )
    }
    if (inputs.isNotEmpty()) {
        pruneImAttachmentDir(dir, inputs.mapTo(HashSet()) { it.localPath })
    }
    return ReceivedImAttachments(inputs, failed)
}

internal fun pruneImAttachmentDir(
    dir: File,
    protectedPaths: Set<String> = emptySet(),
    nowMs: Long = System.currentTimeMillis(),
    maxCount: Int = MAX_IM_FILES_COUNT,
    maxAgeMs: Long = MAX_IM_FILE_AGE_MS
) {
    runCatching {
        val files = dir.listFiles { f -> f.isFile && f.absolutePath !in protectedPaths } ?: return
        val cutoff = nowMs - maxAgeMs
        val fresh = ArrayList<File>(files.size)
        for (file in files) {
            if (file.lastModified() in 1 until cutoff) {
                runCatching { file.delete() }
            } else {
                fresh.add(file)
            }
        }
        if (fresh.size > maxCount) {
            fresh.sortByDescending { it.lastModified() }
            for (i in maxCount until fresh.size) {
                runCatching { fresh[i].delete() }
            }
        }
    }.onFailure { FileLogger.w("ImAttachments", "清理入站临时附件失败", it) }
}
