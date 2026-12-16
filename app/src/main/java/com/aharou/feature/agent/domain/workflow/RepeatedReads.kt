package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.MAX_PARSED_JSON_CHARS
import com.aharou.feature.agent.domain.tool.stripToolTitle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private data class ReadKey(val tool: String, val arguments: Map<String, JsonElement>)

/** 每次从实际保留的消息重建引用，原始工具结果始终留在历史中。 */
internal fun compactRepeatedReads(messages: List<AgentMessage>): List<AgentMessage> {
    val seen = mutableMapOf<ReadKey, AgentMessage.ToolResultMessage>()
    val calls = mutableMapOf<String, ReadKey>()
    var projected: MutableList<AgentMessage>? = null
    for ((index, message) in messages.withIndex()) {
        when (message) {
            is AgentMessage.UserMessage -> {
                calls.clear()
                seen.clear()
            }
            is AgentMessage.AssistantMessage -> {
                calls.clear()
                for (call in message.toolCalls) {
                    val args = call.arguments
                    val eligible = when (call.name) {
                        "readFile" -> "path" in args
                        "search" -> "args" in args || "symbols" in args
                        else -> false
                    }
                    if (eligible) calls[call.id] = ReadKey(call.name, stripToolTitle(args))
                }
            }
            is AgentMessage.ToolResultMessage -> {
                val key = calls.remove(message.id) ?: continue
                if (key.tool != message.toolName) continue
                val raw = message.result
                if (message.images.isNotEmpty() || message.modelResult != null || raw.length < 1024 ||
                    !raw.startsWith("{\"status\":\"success\",") || "\"notifications\"" in raw ||
                    "\"output_path\"" in raw || "\"truncated\":true" in raw || "\"output_truncated\":true" in raw) {
                    seen.remove(key)
                    continue
                }
                val original = seen[key]
                if (original == null || original.id == message.id || original.id.isBlank() ||
                    (original.result != raw && (key.tool != "search" || !sameSearchResult(original.result, raw)))) {
                    seen[key] = message
                    continue
                }
                val reference = "{\"unchanged_since_read\":${JsonPrimitive(original.id)}}"
                if (projected == null) projected = messages.toMutableList()
                projected[index] = message.copy(modelResult = reference)
            }
        }
    }
    return projected ?: messages
}

// 只在同参搜索再次出现时比较，不能把命中源码里的 elapsed_ms 当成工具计时去掉。
private fun sameSearchResult(first: String, second: String): Boolean {
    if (maxOf(first.length, second.length) > MAX_PARSED_JSON_CHARS) return false
    fun withoutTiming(raw: String): JsonObject? {
        val result = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val data = result["data"] as? JsonObject ?: return null
        if (data["truncated"] != JsonPrimitive(false) || "elapsed_ms" !in data) return null
        return JsonObject(result + ("data" to JsonObject(data - "elapsed_ms")))
    }
    val comparable = withoutTiming(first) ?: return false
    return comparable == withoutTiming(second)
}
