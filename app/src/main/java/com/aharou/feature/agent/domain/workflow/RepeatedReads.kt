package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.stripToolTitle
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** 仅压缩同一轮中逐字重复的成功结果。每次从实际保留的消息重新建立引用。 */
internal fun compactRepeatedReads(messages: List<AgentMessage>): List<AgentMessage> {
    val seen = mutableMapOf<Map<String, JsonElement>, AgentMessage.ToolResultMessage>()
    val calls = mutableMapOf<String, Map<String, JsonElement>>()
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
                    if (call.name == "readFile" && "path" in call.arguments) {
                        calls[call.id] = stripToolTitle(call.arguments)
                    }
                }
            }
            is AgentMessage.ToolResultMessage -> {
                if (message.toolName != "readFile") continue
                val key = calls.remove(message.id) ?: continue
                val raw = message.result
                if (message.images.isNotEmpty() || message.modelResult != null || raw.length < 1024 ||
                    !raw.startsWith("{\"status\":\"success\",") || "\"notifications\"" in raw ||
                    "\"output_path\"" in raw || "\"truncated\":true" in raw) {
                    seen.remove(key)
                    continue
                }
                val original = seen[key]
                if (original == null || original.result != raw) {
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
