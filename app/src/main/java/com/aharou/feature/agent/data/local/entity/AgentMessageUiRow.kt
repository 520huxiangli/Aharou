package com.aharou.feature.agent.data.local.entity

/** 仅供聊天列表和归档还原，不能用于模型回放或写回数据库。 */
data class AgentMessageUiRow(
    val id: String,
    val sessionId: String,
    val role: String,
    val timestamp: Long,
    val content: String,
    val toolName: String?,
    val toolArgs: String?,
    val isError: Boolean,
    val reasoning: String?,
    val attachmentsJson: String?,
    val isContextSummary: Boolean,
    val isCompactionMarker: Boolean,
    val inputTokens: Int,
    val outputTokens: Int,
    val cachedInputTokens: Int,
    val error: String?,
    val variantGroupId: String?,
    val variantIndex: Int,
) {
    internal fun forDisplay() = AgentMessageEntity(
        id = id, sessionId = sessionId, role = role, timestamp = timestamp,
        content = content, toolName = toolName, toolArgs = toolArgs, isError = isError,
        reasoning = reasoning, attachmentsJson = attachmentsJson, isContextSummary = isContextSummary,
        isCompactionMarker = isCompactionMarker, inputTokens = inputTokens, outputTokens = outputTokens,
        cachedInputTokens = cachedInputTokens, error = error, variantGroupId = variantGroupId, variantIndex = variantIndex,
    )
}

data class ChatVariantMember(val id: String, val variantIndex: Int)
