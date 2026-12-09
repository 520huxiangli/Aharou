package com.aharou.feature.agent.domain.export

import java.io.File

/**
 * 会话导出用的纯输入模型：不引用 Room 实体、不引用任何 Android 类，便于在 JVM 单测里直接构造。
 *
 * 与数据库行的映射在 [SessionExportMapper]；本包其余部分（格式化、落盘）只认这里的类型。
 */
data class ExportSession(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val providerId: String? = null,
    val model: String? = null,
)

enum class ExportRole { USER, ASSISTANT, TOOL }

/**
 * 附件元信息。**只保留文件名 / MIME / 字节数**，不带设备上的绝对路径，也不带任何二进制本体：
 * 导出文件是给「发给别人」用的，路径属于本机隐私。
 */
data class ExportAttachment(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val isImage: Boolean,
)

data class ExportToolCall(
    val name: String,
    /** 已序列化的 JSON 文本（参数对象）；导出时按 [SessionExporter.TOOL_ARGS_MAX_CHARS] 截断。 */
    val arguments: String? = null,
)

data class ExportMessage(
    val role: ExportRole,
    val timestamp: Long,
    val content: String = "",
    val toolCalls: List<ExportToolCall> = emptyList(),
    /** 仅 TOOL 行：工具名。 */
    val toolName: String? = null,
    /** 仅 TOOL 行：调用参数（JSON 文本），导出时截断。 */
    val toolArgs: String? = null,
    val isError: Boolean = false,
    val reasoning: String? = null,
    val attachments: List<ExportAttachment> = emptyList(),
    /** 仅 ASSISTANT 行：本轮运行失败的提示文本。 */
    val error: String? = null,
) {
    /** 没有任何可读内容（空正文、无工具、无附件）——导出时整条跳过。 */
    fun isBlank(): Boolean =
        content.isBlank() && reasoning.isNullOrBlank() && error.isNullOrBlank() &&
            toolCalls.isEmpty() && toolName.isNullOrBlank() && attachments.isEmpty()
}

enum class ExportFormat(val extension: String) {
    PLAIN_TEXT("txt"),
    JSON("json"),
}

data class ExportFile(
    val file: File,
    val format: ExportFormat,
    val messageCount: Int,
    val byteSize: Long,
)
