package com.aharou.feature.agent.domain.export

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.presentation.MessageRole
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * 数据库 → 导出模型的唯一映射点。格式化与落盘（[SessionExporter]）不认识 Room 实体，
 * 本文件是两者之间唯一会随表结构变化的地方。
 *
 * 过滤口径与界面/回放一致：上下文压缩产生的内部行（[AgentMessageEntity.isCompacted]、
 * isContextSummary、isCompactionMarker）不进导出——用户界面上看不到它们，导出里出现只会让人困惑。
 */
object SessionExportMapper {

    private val json = Json { ignoreUnknownKeys = true }

    fun toExportSession(session: ChatSession): ExportSession = ExportSession(
        id = session.id,
        title = session.title,
        createdAt = session.createdAt,
        updatedAt = session.updatedAt,
        providerId = session.providerId,
        model = session.model,
    )

    /** 行已按时间升序传入（DAO 的 once 查询即按 timestamp 排序）。 */
    fun toExportMessages(rows: List<AgentMessageEntity>): List<ExportMessage> = rows.mapNotNull { row ->
        if (row.isCompacted || row.isContextSummary || row.isCompactionMarker) return@mapNotNull null
        val role = runCatching { MessageRole.valueOf(row.role) }.getOrNull() ?: return@mapNotNull null
        ExportMessage(
            role = when (role) {
                MessageRole.USER -> ExportRole.USER
                MessageRole.ASSISTANT -> ExportRole.ASSISTANT
                MessageRole.TOOL -> ExportRole.TOOL
            },
            timestamp = row.timestamp,
            content = row.content,
            toolCalls = parseToolCalls(row.toolCallsJson),
            toolName = row.toolName,
            toolArgs = row.toolArgs,
            isError = row.isError,
            reasoning = row.reasoning,
            attachments = parseAttachments(row.attachmentsJson),
            error = row.error,
        )
    }

    /** 一步导出单个会话的文本（接入方最常用的入口）。 */
    fun export(
        session: ChatSession,
        rows: List<AgentMessageEntity>,
        format: ExportFormat,
        exportedAt: Long = System.currentTimeMillis(),
    ): String = SessionExporter.export(
        sessions = listOf(toExportSession(session)),
        messages = mapOf(session.id to toExportMessages(rows)),
        format = format,
        exportedAt = exportedAt,
    )

    /** 一步导出单个会话到文件（目录、文件名规则同 [SessionExporter.saveToFile]）。 */
    fun save(
        directory: File,
        session: ChatSession,
        rows: List<AgentMessageEntity>,
        format: ExportFormat,
        exportedAt: Long = System.currentTimeMillis(),
    ): ExportFile = SessionExporter.saveToFile(
        directory = directory,
        sessions = listOf(toExportSession(session)),
        messages = mapOf(session.id to toExportMessages(rows)),
        format = format,
        exportedAt = exportedAt,
    )

    /**
     * `toolCallsJson` 是 `List<ToolCall>`（id / name / arguments 对象）的编码。
     * 这里只取 name 与参数 JSON 文本，不依赖 ToolCall 的类型定义，表结构微调时不至于连编译都过不去。
     */
    private fun parseToolCalls(raw: String?): List<ExportToolCall> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val name = (obj["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val arguments = (obj["arguments"] as? JsonObject)?.toString()
            ExportToolCall(name = name, arguments = arguments)
        }
    }

    private fun parseAttachments(raw: String?): List<ExportAttachment> {
        if (raw.isNullOrBlank()) return emptyList()
        val list = runCatching { json.decodeFromString<List<AttachmentMeta>>(raw) }.getOrNull() ?: return emptyList()
        return list.map {
            ExportAttachment(
                fileName = it.fileName,
                mimeType = it.mimeType,
                sizeBytes = it.sizeBytes,
                isImage = it.isImage,
            )
        }
    }

    /** 只解出导出需要的元信息；`containerPath` / `localPath` 有意不读，避免把本机路径写进导出。 */
    @Serializable
    private data class AttachmentMeta(
        val fileName: String = "",
        val mimeType: String = "",
        val sizeBytes: Long = 0,
        val isImage: Boolean = false,
    )
}
