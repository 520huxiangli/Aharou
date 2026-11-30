package com.aharou.feature.plugin.runtime

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.AllKeysFailedException
import com.aharou.feature.agent.domain.provider.StreamApiException
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginHostPaths
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.google.gson.Gson
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class PluginModelParams(
    val reasoningEffort: String? = null,
    val maxOutputTokens: Int? = null,
    val temperature: Float? = null
)

private class PluginProviderState(val signature: String, val thinkingBlocksJson: String)

/**
 * 插件模型句柄请求的纯解析、参数校验与响应 JSON 编解码辅助。
 * 从 [PluginModelService] 拆出以控制单文件行数，保持原有异常码、文案与字段契约不变。
 */
internal object PluginModelJsonCodec {
    const val MAX_MODELS = 500
    const val MAX_MESSAGES = 200
    const val MAX_MESSAGE_CHARS = 128 * 1024
    const val MAX_MESSAGES_CHARS = 512 * 1024
    const val MAX_TOOL_CALLS = 32
    const val MAX_TOOL_CALL_ARGS_CHARS = 64 * 1024
    const val MAX_REASONING_CHARS = 64 * 1024
    const val MAX_PROVIDER_STATE_CHARS = 256 * 1024
    const val MAX_TOOLS = 64
    const val MAX_START_REQUEST_CHARS = 3 * 1024 * 1024
    const val MAX_CUSTOM_TOOL_DESCRIPTION_CHARS = 600
    const val MAX_TOOL_SCHEMA_CHARS = 64 * 1024
    const val MAX_TOOL_SCHEMAS_CHARS = 256 * 1024
    const val PLUGIN_TOOL_PREFIX = "plugin__"
    val CUSTOM_TOOL_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    val EMPTY_TOOL_SCHEMA = JsonObject(
        mapOf(
            "type" to JsonPrimitive("object"),
            "properties" to JsonObject(emptyMap())
        )
    )
    const val MAX_SYSTEM_PROMPT_CHARS = 64 * 1024
    const val MAX_HANDLE_NAME_CHARS = 64
    const val MAX_REASONING_EFFORT_CHARS = 32
    const val MAX_OUTPUT_TOKENS = 65_536

    const val MAX_FINAL_CONTENT_CHARS = 256 * 1024
    const val MAX_FINAL_REASONING_CHARS = 64 * 1024
    const val MAX_FINAL_TOOL_CALLS = 32
    const val MAX_TOOL_ARGS_CHARS = 64 * 1024
    const val MAX_FINAL_TOOL_ARGS_TOTAL_CHARS = 256 * 1024
    const val MAX_STOP_DETAIL_CHARS = 4_000
    const val MAX_ERROR_MESSAGE_CHARS = 4_000
    const val MAX_ERROR_PARTIAL_CHARS = 32 * 1024

    fun parseMessages(raw: JsonElement?, hostPaths: PluginHostPaths): List<AgentMessage> {
        val array = raw as? JsonArray
            ?: throw paramInvalid("messages must be an array")
        if (array.isEmpty()) throw paramInvalid("messages must not be empty")
        if (array.size > MAX_MESSAGES) throw paramInvalid("too many messages")
        val images = PluginModelImageCodec(hostPaths)
        val toolCallIds = mutableSetOf<String>()
        var totalChars = 0
        return array.mapIndexed { index, element ->
            val item = element as? JsonObject
                ?: throw paramInvalid("messages[$index] must be an object")
            val role = (item["role"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.trim()?.lowercase(Locale.ROOT)
                ?: throw paramInvalid("messages[$index].role is required")
            val content = (item["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw paramInvalid("messages[$index].content is required")
            if (content.length > MAX_MESSAGE_CHARS) {
                throw paramInvalid("messages[$index].content too long")
            }
            totalChars += content.length
            if (totalChars > MAX_MESSAGES_CHARS) throw paramInvalid("messages too large")
            when (role) {
                "user" -> AgentMessage.UserMessage(
                    content = content,
                    images = images.parse(item["images"], index)
                )
                "assistant" -> {
                    val toolCalls = parseToolCalls(item["toolCalls"], index)
                    val reasoning = optionalString(item, "reasoning") ?: ""
                    if (reasoning.length > MAX_REASONING_CHARS) {
                        throw paramInvalid("messages[$index].reasoning too long")
                    }
                    val providerState = parseProviderState(item["providerState"], index)
                    toolCalls.forEach { toolCallIds += it.id }
                    AgentMessage.AssistantMessage(
                        content = content,
                        toolCalls = toolCalls,
                        reasoning = reasoning,
                        signature = providerState.signature,
                        thinkingBlocksJson = providerState.thinkingBlocksJson
                    )
                }
                "tool" -> {
                    val toolCallId = (item["toolCallId"] as? JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw paramInvalid("messages[$index].toolCallId is required")
                    if (toolCallId !in toolCallIds) {
                        throw paramInvalid(
                            "messages[$index].toolCallId does not match a preceding assistant toolCalls"
                        )
                    }
                    val name = (item["name"] as? JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: throw paramInvalid("messages[$index].name is required")
                    AgentMessage.ToolResultMessage(
                        id = toolCallId,
                        toolName = name,
                        result = content,
                        images = images.parse(item["images"], index)
                    )
                }
                else -> throw paramInvalid("messages[$index].role must be user, assistant or tool")
            }
        }
    }

    private fun parseToolCalls(raw: JsonElement?, messageIndex: Int): List<ToolCall> {
        if (raw == null || raw is JsonNull) return emptyList()
        val array = raw as? JsonArray
            ?: throw paramInvalid("messages[$messageIndex].toolCalls must be an array")
        if (array.size > MAX_TOOL_CALLS) {
            throw paramInvalid("messages[$messageIndex].toolCalls has too many entries")
        }
        var totalArgs = 0
        return array.mapIndexed { callIndex, element ->
            val label = "messages[$messageIndex].toolCalls[$callIndex]"
            val item = element as? JsonObject ?: throw paramInvalid("$label must be an object")
            val id = (item["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw paramInvalid("$label.id is required")
            val name = (item["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw paramInvalid("$label.name is required")
            val arguments = item["arguments"] as? JsonObject
                ?: throw paramInvalid("$label.arguments must be an object")
            totalArgs += arguments.toString().length
            if (totalArgs > MAX_TOOL_CALL_ARGS_CHARS) throw paramInvalid("$label.arguments too large")
            ToolCall(id = id, name = name, arguments = arguments)
        }
    }

    private fun parseProviderState(raw: JsonElement?, messageIndex: Int): PluginProviderState {
        if (raw == null || raw is JsonNull) return PluginProviderState("", "")
        val item = raw as? JsonObject
            ?: throw paramInvalid("messages[$messageIndex].providerState must be an object")
        val signature = optionalString(item, "signature") ?: ""
        val thinkingBlocksJson = optionalString(item, "thinkingBlocksJson") ?: ""
        if (signature.length + thinkingBlocksJson.length > MAX_PROVIDER_STATE_CHARS) {
            throw paramInvalid("messages[$messageIndex].providerState too long")
        }
        return PluginProviderState(signature, thinkingBlocksJson)
    }

    fun parseTools(raw: JsonElement?, toolRegistry: ToolRegistry, gson: Gson): List<AgentTool> {
        if (raw == null || raw is JsonNull) return emptyList()
        val array = raw as? JsonArray ?: throw paramInvalid("tools must be an array")
        if (array.size > MAX_TOOLS) throw paramInvalid("too many tools")
        val names = mutableSetOf<String>()
        var totalSchemaChars = 0
        return array.mapIndexed { index, element ->
            val item = element as? JsonObject ?: throw paramInvalid("tools[$index] must be an object")
            val type = (item["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.trim()?.lowercase(Locale.ROOT)
                ?: throw paramInvalid("tools[$index].type is required")
            val name = (item["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw paramInvalid("tools[$index].name is required")
            if (!names.add(name)) throw paramInvalid("duplicate tool name: $name")
            when (type) {
                "app" -> {
                    if (name.startsWith(PLUGIN_TOOL_PREFIX)) {
                        throw PluginHostException(
                            "TOOL_NOT_ALLOWED",
                            "plugin tools cannot be referenced: $name"
                        )
                    }
                    val tool = toolRegistry.getTool(name)
                        ?: throw PluginHostException("TOOL_NOT_FOUND", "tool not found: $name")
                    totalSchemaChars += gson.toJson(tool.toJsonSchema()).length
                    if (totalSchemaChars > MAX_TOOL_SCHEMAS_CHARS) {
                        throw paramInvalid("tool schemas are too large")
                    }
                    tool
                }
                "custom" -> {
                    if (!CUSTOM_TOOL_NAME_REGEX.matches(name)) {
                        throw paramInvalid("tools[$index].name is invalid")
                    }
                    val description = optionalString(item, "description")?.trim() ?: ""
                    if (description.length > MAX_CUSTOM_TOOL_DESCRIPTION_CHARS) {
                        throw paramInvalid("tools[$index].description too long")
                    }
                    val inputSchema = when (val schema = item["inputSchema"]) {
                        null, is JsonNull -> EMPTY_TOOL_SCHEMA
                        is JsonObject -> schema
                        else -> throw paramInvalid("tools[$index].inputSchema must be an object")
                    }
                    val schemaChars = inputSchema.toString().length
                    if (schemaChars > MAX_TOOL_SCHEMA_CHARS) {
                        throw paramInvalid("tools[$index].inputSchema too large")
                    }
                    totalSchemaChars += schemaChars
                    if (totalSchemaChars > MAX_TOOL_SCHEMAS_CHARS) {
                        throw paramInvalid("tool schemas are too large")
                    }
                    PluginModelToolDefinition(
                        name = name,
                        description = description,
                        inputSchema = inputSchema
                    )
                }
                else -> throw paramInvalid("tools[$index].type must be app or custom")
            }
        }
    }

    fun parseParams(raw: JsonElement?): PluginModelParams {
        if (raw == null || raw is JsonNull) return PluginModelParams()
        val obj = raw as? JsonObject ?: throw paramInvalid("params must be an object")
        val reasoningEffort = optionalString(obj, "reasoningEffort")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.also { if (it.length > MAX_REASONING_EFFORT_CHARS) throw paramInvalid("reasoningEffort too long") }
        val maxOutputTokens = optionalInt(obj, "maxOutputTokens")
        val temperature = optionalDouble(obj, "temperature")?.also {
            if (it < 0.0 || it > 2.0) throw paramInvalid("temperature must be in 0..2")
        }?.toFloat()
        return PluginModelParams(
            reasoningEffort = reasoningEffort,
            maxOutputTokens = maxOutputTokens,
            temperature = temperature
        )
    }

    fun validateParams(params: PluginModelParams, metadata: ModelMetadata) {
        params.maxOutputTokens?.let {
            if (it <= 0 || it > MAX_OUTPUT_TOKENS) {
                throw paramInvalid("maxOutputTokens must be in 1..$MAX_OUTPUT_TOKENS")
            }
        }
        if (params.temperature != null && !metadata.supportsCustomTemperature) {
            throw PluginHostException(
                "PARAM_UNSUPPORTED",
                "model does not accept custom temperature: ${metadata.id}"
            )
        }
    }

    fun mergeParams(base: PluginModelParams, overrideParams: PluginModelParams): PluginModelParams =
        PluginModelParams(
            reasoningEffort = overrideParams.reasoningEffort ?: base.reasoningEffort,
            maxOutputTokens = overrideParams.maxOutputTokens ?: base.maxOutputTokens,
            temperature = overrideParams.temperature ?: base.temperature
        )

    fun modelJson(metadata: ModelMetadata): JsonObject = buildJsonObject {
        put("id", metadata.id)
        put("displayName", metadata.displayName)
        put("contextTokens", metadata.contextTokens)
        put("inputTokens", metadata.inputTokens)
        put("outputTokens", metadata.outputTokens)
        put("supportsTools", metadata.supportsTools)
        put("supportsVision", metadata.supportsVision)
        put("supportsReasoning", metadata.supportsReasoning)
        put("supportsCustomTemperature", metadata.supportsCustomTemperature)
        put("supportsImageOutput", metadata.supportsImageOutput)
        put("modelType", metadata.modelType.name.lowercase(Locale.ROOT))
        metadata.reasoningEffortOptions?.takeIf { it.isNotEmpty() }?.let { levels ->
            put("reasoningLevels", JsonArray(levels.map { JsonPrimitive(it) }))
        }
        metadata.inputCostUsdPerM?.let { put("inputCostUsdPerM", it) }
        metadata.outputCostUsdPerM?.let { put("outputCostUsdPerM", it) }
        metadata.cacheReadCostUsdPerM?.let { put("cacheReadCostUsdPerM", it) }
        metadata.cacheWriteCostUsdPerM?.let { put("cacheWriteCostUsdPerM", it) }
        put("source", metadata.source.name.lowercase(Locale.ROOT))
    }

    fun paramsJson(params: PluginModelParams): JsonObject = buildJsonObject {
        params.reasoningEffort?.let { put("reasoningEffort", it) }
        params.maxOutputTokens?.let { put("maxOutputTokens", it) }
        params.temperature?.let { put("temperature", it) }
    }

    fun textEvent(type: String, text: String): JsonObject = buildJsonObject {
        put("type", type)
        put("text", text)
    }

    fun retryEvent(chunk: AIStreamChunk.Retrying): JsonObject = buildJsonObject {
        put("type", "retry")
        put("attempt", chunk.attempt)
        put("maxRetries", chunk.maxRetries)
        put("error", buildJsonObject {
            put("code", chunk.error.kind.name.lowercase(Locale.ROOT))
            chunk.error.statusCode?.let { put("statusCode", it) }
        })
    }

    fun responseJson(response: AIResponse, durationMs: Long): JsonObject = buildJsonObject {
        val content = response.content
        put("content", content.take(MAX_FINAL_CONTENT_CHARS))
        if (content.length > MAX_FINAL_CONTENT_CHARS) put("contentTruncated", true)
        response.reasoning?.takeIf { it.isNotBlank() }?.let { reasoning ->
            put("reasoning", reasoning.take(MAX_FINAL_REASONING_CHARS))
            if (reasoning.length > MAX_FINAL_REASONING_CHARS) put("reasoningTruncated", true)
        }
        if (response.toolCalls.isNotEmpty()) {
            var totalArgs = 0
            var toolCallsTruncated = response.toolCalls.size > MAX_FINAL_TOOL_CALLS
            val calls = response.toolCalls.take(MAX_FINAL_TOOL_CALLS).mapNotNull { call ->
                val arguments = JsonObject(call.arguments)
                val encoded = arguments.toString()
                if (totalArgs + encoded.length > MAX_FINAL_TOOL_ARGS_TOTAL_CHARS) {
                    toolCallsTruncated = true
                    return@mapNotNull null
                }
                totalArgs += encoded.length
                buildJsonObject {
                    put("id", call.id)
                    put("name", call.name)
                    if (encoded.length <= MAX_TOOL_ARGS_CHARS) {
                        put("arguments", arguments)
                    } else {
                        put("arguments", encoded.take(MAX_TOOL_ARGS_CHARS))
                        put("argumentsTruncated", true)
                    }
                }
            }
            put("toolCalls", JsonArray(calls))
            if (toolCallsTruncated) put("toolCallsTruncated", true)
        }
        response.stopReason?.let { put("stopReason", it) }
        response.stopDetail?.let { put("stopDetail", it.take(MAX_STOP_DETAIL_CHARS)) }
        val providerState = buildJsonObject {
            response.signature?.takeIf { it.isNotEmpty() }?.let { put("signature", it) }
            response.thinkingBlocksJson?.takeIf { it.isNotEmpty() }
                ?.let { put("thinkingBlocksJson", it) }
        }
        if (providerState.isNotEmpty()) put("providerState", providerState)
        if (response.images.isNotEmpty()) put("imageCount", response.images.size)
        val images = PluginModelImageCodec.encodeOutput(response.images)
        if (images.array.isNotEmpty()) put("images", images.array)
        if (images.truncated) put("imagesTruncated", true)
        put("usage", buildJsonObject {
            put("input", response.inputTokens)
            put("output", response.outputTokens)
            put("cachedInput", response.cachedInputTokens)
            put("cacheCreation", response.cacheCreationTokens)
        })
        put("durationMs", durationMs)
    }

    fun mapError(error: Throwable): Pair<String, String> = when (error) {
        is PluginHostException -> error.code to error.message
        is AllKeysFailedException -> "ALL_KEYS_FAILED" to (error.message ?: "all keys failed")
        is StreamApiException -> "MODEL_ERROR" to (error.message ?: "model request failed")
        else -> "MODEL_ERROR" to (error.message ?: error.javaClass.simpleName)
    }

    fun sanitizeMessage(message: String, secretValues: List<String>): String {
        var result = message
        secretValues.filter { it.isNotBlank() }.forEach { secret ->
            result = result.replace(secret, "***")
        }
        result = result.filterNot { it.isISOControl() && it != '\n' }
        return result.take(MAX_ERROR_MESSAGE_CHARS)
    }

    fun errorJson(code: String, message: String): JsonObject = buildJsonObject {
        put("code", code)
        put("message", message.take(MAX_ERROR_MESSAGE_CHARS))
    }

    fun optionalString(params: JsonObject, key: String): String? {
        val raw = params[key] ?: return null
        if (raw is JsonNull) return null
        return (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw paramInvalid("$key must be a string")
    }

    fun optionalInt(params: JsonObject, key: String): Int? {
        val raw = params[key] ?: return null
        if (raw is JsonNull) return null
        val value = (raw as? JsonPrimitive)?.longOrNull
            ?: throw paramInvalid("$key must be a number")
        if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
            throw paramInvalid("$key is out of range")
        }
        return value.toInt()
    }

    fun optionalLong(params: JsonObject, key: String): Long? {
        val raw = params[key] ?: return null
        if (raw is JsonNull) return null
        return (raw as? JsonPrimitive)?.longOrNull
            ?: throw paramInvalid("$key must be a number")
    }

    fun optionalDouble(params: JsonObject, key: String): Double? {
        val raw = params[key] ?: return null
        if (raw is JsonNull) return null
        return (raw as? JsonPrimitive)?.doubleOrNull
            ?: throw paramInvalid("$key must be a number")
    }

    fun paramInvalid(message: String): PluginHostException =
        PluginHostException("PARAM_INVALID", message)
}
