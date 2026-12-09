package com.aharou.feature.agent.domain.export

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 把会话导出成两种「人类可读」文本：Markdown 友好的纯文本、结构化 JSON。
 *
 * 与备份（tar.gz）互补：备份用于恢复，导出用于「把这段对话发出去」——贴进 issue、聊天窗口或编辑器。
 *
 * 约束（改动时不要越过）：
 * - 只用 JVM 类（java.io / java.time / kotlinx-serialization），不碰 Android，直接在单测里跑。
 * - 图片等二进制**绝不**成段写进导出：[sanitize] 会把 data URI 与成段 base64 换成占位说明，
 *   附件只保留文件名 / MIME / 字节数。
 * - 工具的输出与入参折叠成短块，超长部分按 [TOOL_RESULT_MAX_CHARS] / [TOOL_ARGS_MAX_CHARS] 截断。
 * - 落盘只写文件，不弹 UI、不申请权限、不碰 SAF，目录与文件名由调用方给。
 */
object SessionExporter {

    /** 工具输出（含工具结果消息的正文）单条最大字符数。 */
    const val TOOL_RESULT_MAX_CHARS = 2000

    /** 工具入参单条最大字符数：参数里的长文件内容不该撑爆导出文件。 */
    const val TOOL_ARGS_MAX_CHARS = 500

    /** 思考过程单条最大字符数。 */
    const val REASONING_MAX_CHARS = 1000

    private const val SESSION_SEPARATOR_WIDTH = 60
    private const val FILE_NAME_MAX_CHARS = 60
    private const val TAIL_MARK = "…（已截断）"

    private val zone: ZoneId = ZoneId.systemDefault()
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm").withZone(zone)
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone)
    private val stampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(zone)
    private val fileStampFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(zone)
    private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneId.of("UTC"))

    private val prettyJson = Json { prettyPrint = true }

    /** `data:image/png;base64,AAAA…`：整段吞掉，只留类型与体积。 */
    private val dataUriRegex = Regex(
        """data:([A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+)?(?:;[^,\s]*)?;base64,([A-Za-z0-9+/=\s]{32,})"""
    )

    /** 没有 `data:` 前缀的成段 base64（截图、文件内容直塞正文时会出现）。 */
    private val rawBase64Regex = Regex("""(?<![A-Za-z0-9+/=])[A-Za-z0-9+/]{512,}={0,2}(?![A-Za-z0-9+/=])""")

    /**
     * 导出一个会话列表。同一会话的消息按 [messages] 里的顺序输出（调用方负责按时间升序）；
     * 缺失的会话按空处理。
     */
    fun export(
        sessions: List<ExportSession>,
        messages: Map<String, List<ExportMessage>>,
        format: ExportFormat,
        exportedAt: Long = System.currentTimeMillis(),
    ): String = when (format) {
        ExportFormat.PLAIN_TEXT -> toPlainText(sessions, messages, exportedAt)
        ExportFormat.JSON -> toJson(sessions, messages, exportedAt)
    }

    /**
     * 写文件：只负责建目录、拼文件名、写 UTF-8 文本，不弹任何 UI。
     *
     * 文件名 = 会话标题（单个会话）或 `aharou-sessions-<n>`（多个）+ `-yyyyMMdd-HHmmss` + 扩展名；
     * 标题里的路径分隔符与控制字符会被替换，空标题回退成会话 id 前 8 位。
     *
     * @return 写好的文件；目录无法创建或写入失败时抛 [java.io.IOException]。
     */
    fun saveToFile(
        directory: File,
        sessions: List<ExportSession>,
        messages: Map<String, List<ExportMessage>>,
        format: ExportFormat,
        exportedAt: Long = System.currentTimeMillis(),
    ): ExportFile {
        require(sessions.isNotEmpty()) { "没有可导出的会话" }
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建导出目录：${directory.absolutePath}")
        }
        val text = export(sessions, messages, format, exportedAt)
        val file = File(directory, fileName(sessions, format, exportedAt))
        file.writeText(text, StandardCharsets.UTF_8)
        val messageCount = sessions.sumOf { messages[it.id].orEmpty().count { m -> !m.isBlank() } }
        return ExportFile(file, format, messageCount, file.length())
    }

    fun fileName(
        sessions: List<ExportSession>,
        format: ExportFormat,
        exportedAt: Long = System.currentTimeMillis(),
    ): String {
        val single = sessions.singleOrNull()
        val base = when {
            sessions.size > 1 -> "aharou-sessions-${sessions.size}"
            single != null -> safeTitle(single)
            else -> "aharou-session"
        }
        return "$base-${fileStampFormat.format(Instant.ofEpochMilli(exportedAt))}.${format.extension}"
    }

    // ── 纯文本 ─────────────────────────────────────────────────────────────

    fun toPlainText(
        sessions: List<ExportSession>,
        messages: Map<String, List<ExportMessage>>,
        exportedAt: Long = System.currentTimeMillis(),
    ): String {
        val out = StringBuilder()
        sessions.forEachIndexed { index, session ->
            if (index > 0) out.append("\n\n").append("=".repeat(SESSION_SEPARATOR_WIDTH)).append("\n\n")
            appendSessionHeader(out, session, messages[session.id].orEmpty(), exportedAt)

            var lastDate: String? = null
            messages[session.id].orEmpty().filterNot { it.isBlank() }.forEach { message ->
                val date = dateFormat.format(Instant.ofEpochMilli(message.timestamp))
                if (date != lastDate) {
                    out.append("\n[").append(date).append("]\n")
                    lastDate = date
                }
                out.append("\n")
                    .append(blockHeader(message))
                    .append("\n")
                    .append(blockBody(message))
                    .append("\n---\n")
            }
        }
        return out.toString()
    }

    private fun appendSessionHeader(
        out: StringBuilder,
        session: ExportSession,
        messages: List<ExportMessage>,
        exportedAt: Long,
    ) {
        out.append("# ").append(session.title.ifBlank { "未命名会话" }).append("\n")
        out.append("- 会话 ID：").append(session.id).append("\n")
        modelLabel(session)?.let { out.append("- 模型：").append(it).append("\n") }
        out.append("- 创建时间：").append(stampFormat.format(Instant.ofEpochMilli(session.createdAt))).append("\n")
        out.append("- 导出时间：").append(stampFormat.format(Instant.ofEpochMilli(exportedAt))).append("\n")
        out.append("- 消息数：").append(messages.count { !it.isBlank() }).append("\n")
    }

    private fun modelLabel(session: ExportSession): String? {
        val provider = session.providerId?.takeIf { it.isNotBlank() }
        val model = session.model?.takeIf { it.isNotBlank() }
        return when {
            provider != null && model != null -> "$provider / $model"
            model != null -> model
            provider != null -> provider
            else -> null
        }
    }

    private fun blockHeader(message: ExportMessage): String {
        val time = clockFormat.format(Instant.ofEpochMilli(message.timestamp))
        return when (message.role) {
            ExportRole.USER -> "[User] $time"
            ExportRole.ASSISTANT -> "[Assistant] $time"
            ExportRole.TOOL -> buildString {
                append("[Tool: ").append(message.toolName?.takeIf { it.isNotBlank() } ?: "unknown").append("] ").append(time)
                if (message.isError) append("（失败）")
            }
        }
    }

    private fun blockBody(message: ExportMessage): String {
        val parts = mutableListOf<String>()
        message.reasoning?.takeIf { it.isNotBlank() }?.let {
            parts += "（思考）" + truncate(sanitize(it), REASONING_MAX_CHARS)
        }
        if (message.role == ExportRole.TOOL) {
            message.toolArgs?.takeIf { it.isNotBlank() }?.let {
                parts += "参数：" + truncate(sanitize(it), TOOL_ARGS_MAX_CHARS)
            }
        }
        if (message.content.isNotBlank()) {
            val body = sanitize(message.content).trim()
            parts += if (message.role == ExportRole.TOOL) {
                truncate(body, TOOL_RESULT_MAX_CHARS)
            } else {
                body
            }
        }
        message.toolCalls.forEach { call ->
            val callText = buildString {
                append("[工具调用] ").append(call.name)
                call.arguments?.takeIf { it.isNotBlank() }?.let {
                    append("\n参数：").append(truncate(sanitize(it), TOOL_ARGS_MAX_CHARS))
                }
            }
            parts += callText
        }
        message.attachments.forEach { parts += attachmentLabel(it) }
        message.error?.takeIf { it.isNotBlank() }?.let {
            parts += "[错误] " + truncate(sanitize(it), TOOL_RESULT_MAX_CHARS)
        }
        return parts.joinToString("\n\n")
    }

    private fun attachmentLabel(attachment: ExportAttachment): String {
        val meta = buildString {
            append(attachment.fileName.ifBlank { "未命名文件" })
            append("（").append(attachment.mimeType.ifBlank { "未知类型" })
            if (attachment.sizeBytes > 0) append("，").append(formatSize(attachment.sizeBytes))
            append("）")
        }
        return if (attachment.isImage || attachment.mimeType.startsWith("image/")) {
            "[图片，已省略] $meta"
        } else {
            "[附件，已省略] $meta"
        }
    }

    // ── JSON ──────────────────────────────────────────────────────────────

    fun toJson(
        sessions: List<ExportSession>,
        messages: Map<String, List<ExportMessage>>,
        exportedAt: Long = System.currentTimeMillis(),
    ): String {
        val root = buildJsonObject {
            put("schemaVersion", 1)
            put("exportedAt", iso(exportedAt))
            put("sessions", buildJsonArray {
                sessions.forEach { session ->
                    add(sessionJson(session, messages[session.id].orEmpty()))
                }
            })
        }
        return prettyJson.encodeToString(JsonElement.serializer(), root) + "\n"
    }

    private fun sessionJson(session: ExportSession, messages: List<ExportMessage>) = buildJsonObject {
        put("id", session.id)
        put("title", session.title)
        put("createdAt", iso(session.createdAt))
        put("updatedAt", iso(session.updatedAt))
        session.providerId?.takeIf { it.isNotBlank() }?.let { put("providerId", it) }
        session.model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
        put("messages", buildJsonArray {
            messages.filterNot { it.isBlank() }.forEach { add(messageJson(it)) }
        })
    }

    private fun messageJson(message: ExportMessage) = buildJsonObject {
        put("role", message.role.name.lowercase())
        put("timestamp", iso(message.timestamp))
        if (message.content.isNotBlank()) {
            val body = sanitize(message.content).trim()
            put("content", if (message.role == ExportRole.TOOL) truncate(body, TOOL_RESULT_MAX_CHARS) else body)
        }
        message.reasoning?.takeIf { it.isNotBlank() }?.let {
            put("reasoning", truncate(sanitize(it), REASONING_MAX_CHARS))
        }
        message.toolName?.takeIf { it.isNotBlank() }?.let { put("toolName", it) }
        message.toolArgs?.takeIf { it.isNotBlank() }?.let {
            put("arguments", truncate(sanitize(it), TOOL_ARGS_MAX_CHARS))
        }
        if (message.isError) put("isError", true)
        message.error?.takeIf { it.isNotBlank() }?.let {
            put("error", truncate(sanitize(it), TOOL_RESULT_MAX_CHARS))
        }
        if (message.toolCalls.isNotEmpty()) {
            put("toolCalls", buildJsonArray {
                message.toolCalls.forEach { call ->
                    add(buildJsonObject {
                        put("name", call.name)
                        call.arguments?.takeIf { it.isNotBlank() }?.let {
                            put("arguments", truncate(sanitize(it), TOOL_ARGS_MAX_CHARS))
                        }
                    })
                }
            })
        }
        if (message.attachments.isNotEmpty()) {
            put("attachments", buildJsonArray {
                message.attachments.forEach { attachment ->
                    add(buildJsonObject {
                        put("fileName", attachment.fileName)
                        put("mimeType", attachment.mimeType)
                        put("sizeBytes", attachment.sizeBytes)
                        put("omitted", true)
                    })
                }
            })
        }
    }

    // ── 工具函数（单测直接覆盖） ────────────────────────────────────────────

    /**
     * 把正文里的内嵌二进制换成占位说明：
     * - `data:image/png;base64,…` → `[图片，已省略（image/png，约 12.3 KB）]`
     * - 没有 `data:` 前缀的成段 base64 → `[二进制数据，已省略（约 1.2 MB）]`
     *
     * 只认长度 ≥ 32 的 data URI 与 ≥ 512 的裸 base64，避免把普通短串、hash 误判。
     */
    fun sanitize(text: String): String {
        if (text.isEmpty()) return text
        var result = text
        if (result.contains("data:")) {
            result = dataUriRegex.replace(result) { match ->
                val mime = match.groupValues[1].ifBlank { "application/octet-stream" }
                omittedMark(mime, base64ByteCount(match.groupValues[2]))
            }
        }
        result = rawBase64Regex.replace(result) { match ->
            "[二进制数据，已省略（约 ${formatSize(base64ByteCount(match.value))}）]"
        }
        return result
    }

    fun truncate(text: String, maxChars: Int): String =
        if (maxChars <= 0 || text.length <= maxChars) text else text.take(maxChars) + TAIL_MARK

    private fun omittedMark(mime: String, bytes: Long): String =
        if (mime.startsWith("image/")) {
            "[图片，已省略（$mime，约 ${formatSize(bytes)}）]"
        } else {
            "[二进制数据，已省略（$mime，约 ${formatSize(bytes)}）]"
        }

    private fun base64ByteCount(payload: String): Long {
        val cleanLength = payload.count { !it.isWhitespace() }
        return (cleanLength.toLong() * 3) / 4
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${bytes} B" else String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    private fun safeTitle(session: ExportSession): String {
        val cleaned = session.title
            .replace(Regex("""[/\\:*?"<>|\u0000-\u001f]"""), "-")
            .trim()
            .take(FILE_NAME_MAX_CHARS)
            .trim()
        return cleaned.ifBlank { "session-" + session.id.take(8) }
    }

    private fun iso(ms: Long): String = isoFormat.format(Instant.ofEpochMilli(ms))
}
