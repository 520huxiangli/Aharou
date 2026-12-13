package com.aharou.feature.agent.presentation.component

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.aharou.R
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.tool.file.ImageCompressor
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.DIRECTORY_MIME_TYPE
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

internal data class UploadedWorkspaceFile(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val image: AgentImage? = null
)

internal data class PendingUploadAttachment(
    val fileName: String,
    val containerPath: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val image: AgentImage? = null,
    /** 来自外部分享（ACTION_SEND / VIEW）：切会话时保留，避免刚投进来就被清掉。 */
    val fromShare: Boolean = false,
)

internal val PendingUploadAttachment.isImage: Boolean
    get() = image != null

private fun List<PendingUploadAttachment>.toAttachmentText(context: Context): String {
    if (isEmpty()) return ""
    val hasDirectory = any { it.mimeType == DIRECTORY_MIME_TYPE }
    return buildString {
        append(context.getString(R.string.chat_attachment_prefix))
        this@toAttachmentText.forEach { attachment ->
            append('\n')
            append("- ")
            append(attachment.fileName)
            if (attachment.mimeType == DIRECTORY_MIME_TYPE) {
                append(context.getString(R.string.chat_attachment_directory_suffix))
            }
            append("：")
            append(attachment.containerPath)
        }
        // 目录附件只有路径、没有内容，点明一句，免得模型当成空文件或以为内容已在上下文里。
        if (hasDirectory) {
            append('\n')
            append(context.getString(R.string.chat_attachment_directory_hint))
        }
    }
}

private fun appendAttachmentsToRequest(
    context: Context,
    request: String,
    attachments: List<PendingUploadAttachment>
): String {
    val attachmentText = attachments.toAttachmentText(context)
    if (attachmentText.isBlank()) return request
    if (request.isBlank()) return attachmentText
    return request.trimEnd() + "\n\n" + attachmentText
}

internal fun UploadedWorkspaceFile.toPendingAttachment(): PendingUploadAttachment =
    PendingUploadAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )

internal fun AgentAttachment.toPendingAttachment(): PendingUploadAttachment {
    val image = if (isImage && localPath.isNotBlank()) {
        val file = File(localPath)
        if (file.exists() && file.isFile && file.length() > 0) {
            try {
                val (base64, mime) = attachmentImageBase64(file, mimeType.ifBlank { "image/jpeg" })
                AgentImage(mimeType = mime, base64Data = base64, path = containerPath)
            } catch (e: Exception) {
                null
            }
        } else null
    } else null

    return PendingUploadAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )
}

/**
 * 附件图片进请求用的 base64：最长边超过 [ImageCompressor.HIGH_MAX_EDGE] 或文件体积超过
 * [ImageCompressor.HIGH_TARGET_BYTES] 时走采样压缩管线，避免几 MB 的 PNG/JPEG 原样读进内存再膨胀成 base64；
 * 小图则原样读出——重编码反而可能变大。动图（GIF）不转静态 JPEG；压不动时回退原字节，宁大不丢。
 */
private fun attachmentImageBase64(file: File, fallbackMime: String): Pair<String, String> {
    if (fallbackMime != "image/gif") {
        val bounds = ImageCompressor.decodeBounds(file)
        val longEdge = bounds?.let { maxOf(it.width, it.height) } ?: 0
        if (longEdge > ImageCompressor.HIGH_MAX_EDGE || file.length() > ImageCompressor.HIGH_TARGET_BYTES) {
            runCatching {
                ImageCompressor.encodeToJpeg(file, ImageCompressor.HIGH_MAX_EDGE, ImageCompressor.HIGH_TARGET_BYTES)
            }.getOrNull()?.let { return it.base64Data to "image/jpeg" }
        }
    }
    return ImageCompressor.rawBase64(file.readBytes()) to fallbackMime
}

private fun PendingUploadAttachment.toAgentAttachment(): AgentAttachment =
    AgentAttachment(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localPath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        isImage = isImage
    )

internal fun List<PendingUploadAttachment>.toAgentAttachments(): List<AgentAttachment> =
    map { it.toAgentAttachment() }

internal class AttachmentRequest(
    val modelRequest: String,
    val images: List<AgentImage>,
    val attachments: List<AgentAttachment>
)

// 图片副本不携带可供模型读文件的路径。排队后模型可能改变，由发送层决定传图还是本机 OCR。
internal fun prepareAttachmentRequest(
    context: Context,
    text: String,
    pending: List<PendingUploadAttachment>,
    records: List<AgentAttachment> = pending.toAgentAttachments()
): AttachmentRequest = AttachmentRequest(
    appendAttachmentsToRequest(context, text, pending), pending.mapNotNull { it.image }, records
)

internal suspend fun restoreAttachmentRequest(
    context: Context,
    text: String,
    attachmentsJson: String?
): AttachmentRequest = withContext(Dispatchers.IO) {
    val records = decodeAttachmentJson(attachmentsJson)
    // 本地副本失效时仍保留原来的路径与图片标记，不能把附件永久改成普通文件。
    val pending = records.map { it.toPendingAttachment() }
    prepareAttachmentRequest(context, text, pending, records)
}

internal fun maxAttachmentMessage(context: Context, max: Int): String =
    context.getString(R.string.chat_attachment_max, max)

internal fun uploadSuccessMessage(context: Context, count: Int): String =
    context.getString(R.string.chat_attachment_uploaded, count)

internal fun partialUploadMessage(context: Context, count: Int): String =
    context.getString(R.string.chat_attachment_uploaded_partial, count)

internal fun selectedAttachments(
    uris: List<Uri>,
    currentCount: Int
): List<Uri> = uris.take((MAX_PENDING_ATTACHMENTS - currentCount).coerceAtLeast(0))

internal fun hasAttachmentSlots(currentCount: Int): Boolean =
    currentCount < MAX_PENDING_ATTACHMENTS

private fun imageLimitError(context: Context): String =
    context.getString(R.string.chat_image_too_large, formatBytes(MAX_IMAGE_UPLOAD_BYTES))

internal fun emptyWorkspaceMessage(context: Context): String =
    context.getString(R.string.chat_select_workspace_first)

internal fun unreadableFileMessage(context: Context): String =
    context.getString(R.string.chat_read_file_failed)

internal fun uploadFallbackError(context: Context): String =
    context.getString(R.string.chat_upload_failed)

private fun unsupportedImageTypeError(context: Context): String =
    context.getString(R.string.chat_unsupported_image_type)

private fun uploadFileName(context: Context, uri: Uri): String =
    context.displayName(uri).ifBlank { "upload" }

private fun safeUploadFileName(context: Context, uri: Uri): String =
    sanitizeUploadFileName(uploadFileName(context, uri))

private fun imageMimeType(context: Context, uri: Uri, fileName: String): String =
    resolveImageMimeType(context, uri, fileName)

private fun fileMimeType(context: Context, uri: Uri, fileName: String): String =
    context.contentResolver.getType(uri)?.lowercase()
        ?: when (fileName.substringAfterLast('.', "").lowercase()) {
            "txt", "md", "kt", "java", "js", "ts", "json", "xml", "html", "css", "py", "sh", "gradle", "kts" -> "text/plain"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }

internal suspend fun copyUriToWorkspace(
    context: Context,
    uri: Uri,
    fileAccess: FileAccessProvider,
    includeImageData: Boolean = false
): UploadedWorkspaceFile = withContext(Dispatchers.IO) {
    val attachmentsDir = "${WorkspacePathMapper.CONTAINER_ROOT}/.aharou/attachments"
    val fileName = uniqueUploadName(fileAccess, attachmentsDir, safeUploadFileName(context, uri))
    val containerPath = "$attachmentsDir/$fileName"

    val mimeType = if (includeImageData) {
        imageMimeType(context, uri, fileName)
    } else {
        fileMimeType(context, uri, fileName)
    }

    // 图片先按 provider 报的大小拦一道；SIZE 拿不到时由下面流式限额包装流兜底拦截。
    if (includeImageData) {
        val declared = context.contentSize(uri)
        if (declared != null && declared > MAX_IMAGE_UPLOAD_BYTES) error(imageLimitError(context))
    }

    val sizeBytes: Long = try {
        context.contentResolver.openInputStream(uri)?.use { raw ->
            val stream = if (includeImageData) BoundedUploadInputStream(raw, MAX_IMAGE_UPLOAD_BYTES) { imageLimitError(context) } else raw
            fileAccess.writeStream(containerPath, stream, overwrite = true)
        } ?: error(unreadableFileMessage(context))
    } catch (e: Exception) {
        runCatching { fileAccess.delete(containerPath) }
        throw e
    }

    // 缩略图与图片采样压缩需要本地文件：本地模式直接给宿主文件，远程模式下载到临时文件，避免 20MB 原图整块 readBytes() 进堆
    val localFile = fileAccess.copyToLocal(containerPath)
    val image: AgentImage? = if (includeImageData) {
        val (base64, outMime) = attachmentImageBase64(localFile, mimeType)
        AgentImage(mimeType = outMime, base64Data = base64, path = containerPath)
    } else {
        null
    }

    UploadedWorkspaceFile(
        fileName = fileName,
        containerPath = containerPath,
        localPath = localFile.absolutePath,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        image = image
    )
}

private fun Context.displayName(uri: Uri): String {
    val fromProvider = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index).orEmpty() else ""
    }.orEmpty()
    if (fromProvider.isNotBlank()) return fromProvider
    // file:// 之类没有真实 provider（如分享 intent 直接给路径），退回路径末段。
    return uri.lastPathSegment.orEmpty()
}

private fun Context.contentSize(uri: Uri): Long? {
    return contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
        if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
    }
}

private fun sanitizeUploadFileName(name: String): String {
    val cleaned = name
        .map { ch -> if (ch.code < 32 || ch in "\\/:*?\"<>|") '_' else ch }
        .joinToString("")
        .trim()
        .trim('.')
    return cleaned.ifBlank { "upload" }.take(160)
}

private fun uniqueUploadName(fileAccess: FileAccessProvider, dir: String, fileName: String): String {
    if (!fileAccess.exists("$dir/$fileName")) return fileName

    val dotIndex = fileName.lastIndexOf('.')
    val stem = if (dotIndex > 0) fileName.substring(0, dotIndex) else fileName
    val extension = if (dotIndex > 0) fileName.substring(dotIndex) else ""
    var index = 1
    while (fileAccess.exists("$dir/$stem-$index$extension")) {
        index += 1
    }
    return "$stem-$index$extension"
}

private fun resolveImageMimeType(context: Context, uri: Uri, fileName: String): String {
    val mime = context.contentResolver.getType(uri)?.lowercase()
    if (mime != null && mime in SUPPORTED_IMAGE_MIME_TYPES) return mime

    val byExtension = when (fileName.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> null
    }
    if (byExtension != null) return byExtension
    error(unsupportedImageTypeError(context))
}

private val SUPPORTED_IMAGE_MIME_TYPES = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp"
)

// 选图门槛只影响「能不能选进来」，不是模型上限：图片进请求前会经 ImageCompressor 采样解码
// （inSampleSize）并压到最长边 1536 / 目标 ~512KB。20MB 已经覆盖手机原图（12MP 常见 4~8MB）；
// 再往上加只会让 base64 字符串在选中到发送之间常驻内存更久。
private const val MAX_IMAGE_UPLOAD_BYTES = 20L * 1024 * 1024
internal const val MAX_PENDING_ATTACHMENTS = 8

internal fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(java.util.Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(java.util.Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

/**
 * 附件 JSON 解不开按无附件处理：老记录或手改过的数据不该让整轮对话失败。
 * 配置与 ViewModel 里那份保持 ignoreUnknownKeys 一致，否则新增字段会把旧记录读炸。
 */
internal fun decodeAttachmentJson(raw: String?): List<AgentAttachment> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching { ATTACHMENT_JSON.decodeFromString<List<AgentAttachment>>(raw) }.getOrDefault(emptyList())
}

private val ATTACHMENT_JSON = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

private class BoundedUploadInputStream(
    delegate: InputStream,
    private val maxBytes: Long,
    private val errorMessage: () -> String,
) : FilterInputStream(delegate) {
    private var totalRead = 0L

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) account(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) account(n)
        return n
    }

    private fun account(n: Int) {
        totalRead += n
        if (totalRead > maxBytes) error(errorMessage())
    }
}
