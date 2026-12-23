package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.ocr.TesseractOcrEngine
import com.aharou.feature.agent.domain.prompt.MemoryPrefixInjector
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider.RequestMemory
import com.aharou.feature.agent.domain.prompt.TaskRuleMatcher
import com.aharou.feature.agent.domain.prompt.TurnDynamicPrefixInjector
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
    val inlineKeys: List<Pair<String, String>>,
)

internal class RequestProjector(
    private val systemPrompt: String,
    private val tools: List<AgentTool>,
    private val supportsVision: Boolean,
    private val ocrEnabled: Boolean,
    private val ocrEngine: TesseractOcrEngine,
    private val trimRounds: Int,
    private val turnDynamicPrefix: String? = null,
) {
    suspend fun project(history: List<AgentMessage>, memory: RequestMemory?): RequestProjection =
        withContext(Dispatchers.Default) {
            val images = prepareImages(history)
            val recent = keepNewestImages(images).trimToRecentRounds(trimRounds).withoutMissingToolImages()
            val loadedRuleSource = if (turnDynamicPrefix.isNullOrBlank()) systemPrompt else "$systemPrompt\n\n$turnDynamicPrefix"
            val folded = compactLoadedRules(compactRepeatedReads(foldStoredToolResults(recent)), loadedRuleSource)
            val withMemory = MemoryPrefixInjector.inject(folded, memory?.content)
            val messages = TurnDynamicPrefixInjector.inject(withMemory, turnDynamicPrefix)
            RequestProjection(
                messages,
                ContextTokenEstimator.breakdown(systemPrompt, messages, tools),
                if (withMemory === folded) emptyList() else memory?.names.orEmpty(),
                if (withMemory === folded) emptyList() else memory?.inlineKeys.orEmpty(),
            )
        }

    // 不读取图片正文来构造校准指纹。图片内容无法仅凭路径验证，直接按新请求估算。
    suspend fun fingerprint(projection: RequestProjection): ByteArray? = withContext(Dispatchers.Default) {
        if (projection.messages.any { it.imageCount() != 0 }) return@withContext null
        val fixed = buildList {
            add(systemPrompt)
            add("$supportsVision/$ocrEnabled/$trimRounds")
            for (tool in tools) {
                add(tool.name)
                add(tool.description)
                add(schemaJson.toJson(tool.toJsonSchema()))
            }
        }
        historyDigest(projection.messages, fixed)
    }

    private companion object { val schemaJson = com.google.gson.Gson() }

    // 校准和压缩前后可共用同一消息。按对象而非 id 复用，避免读到改写前的内容。
    private val recognized = java.util.IdentityHashMap<AgentMessage, AgentMessage>()

    // 私有缓存可能在重建历史之后被系统回收，只检查本次预算实际保留的图片。
    private fun List<AgentMessage>.withoutMissingToolImages(): List<AgentMessage> {
        var result: MutableList<AgentMessage>? = null
        for ((index, message) in withIndex()) {
            if (message !is AgentMessage.ToolResultMessage || message.images.isEmpty()) continue
            val valid = message.images.filter { it.base64Data.isNotBlank() }
            if (valid.size == message.images.size) continue
            if (result == null) result = toMutableList()
            result[index] = message.copy(images = valid)
        }
        return result ?: this
    }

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

internal class LlmCallBudgetState(private val cache: TurnCache<UsageCheckpoint>) {
    var baselineEstimate = 0
        private set
    var baselineUsage = 0
        private set
    var compactionAttemptFailed = false
    var overflowRecoveryAttempted = false
    private var initialized = false
    private var scope: TurnScope? = null

    fun resetBaseline() {
        baselineEstimate = 0
        baselineUsage = 0
    }

    // 无对应发送记录时，恢复出的历史不能和旧用量做差。轮内压缩清零后也不再重建。
    suspend fun initialize(
        context: AgentContext, projector: RequestProjector, memory: RequestMemory?,
        current: TurnScope?, history: List<AgentMessage>, masked: Boolean
    ) {
        val changed = scope != current
        scope = current
        if (changed) resetBaseline()
        if (initialized) return
        initialized = true
        if (current == null || masked || context.lastInputTokens <= 0) return
        val saved = cache[current] ?: return
        val reply = context.history.lastOrNull() as? AgentMessage.AssistantMessage ?: return
        if (reply.id != saved.replyId || reply.inputTokens != saved.usage || context.lastInputTokens != saved.usage) return
        if (history.size != context.history.size + 1 || history[history.lastIndex - 1] != reply) return
        val previous = projector.project(history.subList(0, history.lastIndex - 1), memory)
        if (previous.breakdown.total != saved.estimate) return
        val fingerprint = projector.fingerprint(previous) ?: return
        if (!saved.fingerprint.contentEquals(fingerprint)) return
        baselineEstimate = saved.estimate
        baselineUsage = saved.usage
    }

    suspend fun record(
        projector: RequestProjector, projection: RequestProjection, usage: Int, replyId: String, finalUnmasked: Boolean
    ) {
        baselineEstimate = projection.breakdown.total
        baselineUsage = usage
        val current = scope ?: return
        if (usage <= 0 || !finalUnmasked) return
        val fingerprint = projector.fingerprint(projection) ?: return
        cache[current] = UsageCheckpoint(replyId, usage, baselineEstimate, fingerprint)
    }
}
