package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.ocr.TesseractOcrEngine
import com.aharou.feature.agent.domain.prompt.MemoryPrefixInjector
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider.RequestMemory
import com.aharou.feature.agent.domain.prompt.TaskRuleMatcher
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.MAX_PARSED_JSON_CHARS
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.foldStoredToolResults
import com.aharou.feature.agent.domain.tool.toTransportString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 仅供当次请求使用，不能把折叠结果或记忆前缀写回会话历史。 */
internal class RequestProjection(
    val messages: List<AgentMessage>,
    val breakdown: ContextBreakdown,
    val injectedNames: List<String>,
)

internal class RequestProjector(
    private val systemPrompt: String,
    private val tools: List<AgentTool>,
    private val supportsVision: Boolean,
    private val ocrEnabled: Boolean,
    private val ocrEngine: TesseractOcrEngine,
    private val trimRounds: Int,
) {
    suspend fun project(history: List<AgentMessage>, memory: RequestMemory?): RequestProjection =
        withContext(Dispatchers.Default) {
            val images = prepareImages(history)
            val recent = keepNewestImages(images).trimToRecentRounds(trimRounds)
            val folded = compactLoadedRules(compactRepeatedReads(foldStoredToolResults(recent)), systemPrompt)
            val messages = MemoryPrefixInjector.inject(folded, memory?.content)
            RequestProjection(
                messages,
                ContextTokenEstimator.breakdown(systemPrompt, messages, tools),
                if (messages === folded) emptyList() else memory?.names.orEmpty(),
            )
        }

    // 校准和压缩前后可共用同一消息。按对象而非 id 复用，避免读到改写前的内容。
    private val recognized = java.util.IdentityHashMap<AgentMessage, AgentMessage>()

    private suspend fun prepareImages(history: List<AgentMessage>): List<AgentMessage> {
        if (supportsVision) return history
        return history.map { message ->
            val hasImage = when (message) {
                is AgentMessage.UserMessage -> message.images.isNotEmpty()
                is AgentMessage.ToolResultMessage -> message.images.isNotEmpty()
                is AgentMessage.AssistantMessage -> false
            }
            if (!hasImage) message else recognized.getOrPut(message) {
                sanitizeImagesForModel(listOf(message), false, ocrEnabled, ocrEngine).single()
            }
        }
    }
}

// 只折叠实际请求中已有的完整正文。原样匹配工具信封，带通知、附件或额外字段的记录不能丢。
internal fun compactLoadedRules(messages: List<AgentMessage>, systemPrompt: String): List<AgentMessage> {
    if (TaskRuleMatcher.LOADED_HEADER !in systemPrompt) return messages
    var projected: MutableList<AgentMessage>? = null
    for ((index, message) in messages.withIndex()) {
        if (message !is AgentMessage.ToolResultMessage || message.toolName != "loadRule" ||
            message.modelResult != null || message.images.isNotEmpty() || message.result.length > MAX_PARSED_JSON_CHARS) continue
        val result = runCatching { Json.parseToJsonElement(message.result) as? JsonObject }.getOrNull() ?: continue
        val data = result["data"] as? JsonPrimitive ?: continue
        if (!data.isString || data.content.isBlank() || message.result != ToolResult.Success(data).toTransportString()) continue
        if (!TaskRuleMatcher.containsBody(systemPrompt, data.content)) continue
        if (projected == null) projected = messages.toMutableList()
        projected[index] = message.copy(modelResult = "{\"status\":\"success\",\"rule_in_system_prompt\":true}")
    }
    return projected ?: messages
}

internal class LlmCallBudgetState {
    var baselineEstimate = 0
    var baselineUsage = 0
    var compactionAttemptFailed = false
    var overflowRecoveryAttempted = false
    private var initialized = false

    // 只在本轮首次请求重建上轮基线。压缩清空基线后不能再用旧历史校准。
    suspend fun initialize(context: AgentContext, projector: RequestProjector, memory: RequestMemory?) {
        if (initialized) return
        initialized = true
        if (context.lastInputTokens <= 0) return
        val history = context.history
        val index = history.indexOfLast { it is AgentMessage.AssistantMessage && it.inputTokens > 0 }
        if (index < 0) return
        val previous = projector.project(history.take(index), memory)
        baselineEstimate = previous.breakdown.total
        baselineUsage = (history[index] as AgentMessage.AssistantMessage).inputTokens
    }
}
