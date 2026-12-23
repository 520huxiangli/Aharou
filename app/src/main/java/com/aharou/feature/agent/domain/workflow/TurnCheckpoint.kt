package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.tool.modelToolResultText
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject

internal data class TurnScope(val session: String, val provider: String, val model: String) {
    companion object {
        fun forSession(session: String?, provider: String, model: String): TurnScope? =
            if (session.isNullOrBlank() || provider.isBlank() || model.isBlank()) null
            else TurnScope(session, provider, model)
    }
}

/** 每个会话只保留最后一个模型的记录，不保留消息对象或文件内容。 */
internal class TurnCache<T> {
    private val entries = LinkedHashMap<String, Pair<TurnScope, T>>(8, 0.75f, true)

    @Synchronized operator fun get(scope: TurnScope): T? =
        entries[scope.session]?.takeIf { it.first == scope }?.second

    @Synchronized operator fun set(scope: TurnScope, value: T) {
        entries[scope.session] = scope to value
        if (entries.size > 8) entries.remove(entries.keys.first())
    }
}

private data class ModeReminderStamp(val mode: AgentMode, val fingerprint: ByteArray)

internal class ModeReminderCache {
    private val cache = TurnCache<ModeReminderStamp>()

    @Synchronized
    fun take(session: String?, root: String, mode: AgentMode, text: String?): String? {
        if (session.isNullOrBlank()) return text
        val scope = TurnScope(session, root, "mode-reminder")
        val fingerprint = historyDigest(emptyList(), listOf(text.orEmpty()))
        val previous = cache[scope]
        if (previous?.mode == mode && fingerprint.contentEquals(previous.fingerprint)) return null
        cache[scope] = ModeReminderStamp(mode, fingerprint)
        return text
    }
}

internal class UsageCheckpoint(
    val replyId: String, val usage: Int, val estimate: Int, val fingerprint: ByteArray
)

internal class TrimCheckpoint(
    val policy: List<Int>, val extent: IntArray, val lastKey: String,
    val historySize: Int, val fingerprint: ByteArray
)

/** 校验上次规划的完整历史，包含当时保留的尾部。撤回尾部后原切点可能过深。 */
internal class TrimReuse(
    private val cache: TurnCache<TrimCheckpoint>, private val scope: TurnScope,
    inputBudget: Int, hardPercent: Int, softThreshold: Int, sendsImages: Boolean
) {
    private val policy = listOf(inputBudget, hardPercent, softThreshold, if (sendsImages) 1 else 0)

    fun lookup(messages: List<AgentMessage>, keys: List<String>, older: Int): IntArray? {
        val saved = cache[scope] ?: return null
        val end = saved.extent.maxOrNull() ?: return null
        if (policy != saved.policy || end !in 1..older || keys.getOrNull(end - 1) != saved.lastKey) return null
        if (saved.historySize > messages.size || messages.getOrNull(saved.historySize) is AgentMessage.ToolResultMessage) return null
        val prefix = messages.subList(0, saved.historySize)
        if (!saved.fingerprint.contentEquals(historyDigest(prefix))) return null
        return saved.extent.copyOf()
    }

    fun remember(messages: List<AgentMessage>, keys: List<String>, extent: IntArray) {
        val count = extent.maxOrNull() ?: return
        val lastKey = keys.getOrNull(count - 1) ?: return
        cache[scope] = TrimCheckpoint(policy, extent.copyOf(), lastKey, messages.size, historyDigest(messages))
    }
}

// 长度分隔字段，不能只比消息 id：同一条工具记录的结果可以原地更新。图片不读取懒加载的正文。
internal fun historyDigest(messages: List<AgentMessage>, fixed: List<String> = emptyList()): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    fun field(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        for (shift in 24 downTo 0 step 8) digest.update((bytes.size ushr shift).toByte())
        digest.update(bytes)
    }
    field(fixed.size.toString())
    fixed.forEach(::field)
    for (message in messages) {
        val images = when (message) {
            is AgentMessage.UserMessage -> {
                field("user"); field(message.id); field(message.content)
                message.images
            }
            is AgentMessage.AssistantMessage -> {
                field("assistant"); field(message.id); field(message.content); field(message.reasoning)
                field(message.signature); field(message.thinkingBlocksJson); field(message.toolCalls.size.toString())
                for (call in message.toolCalls) {
                    field(call.id); field(call.name); field(JsonObject(call.arguments).toString())
                }
                message.images
            }
            is AgentMessage.ToolResultMessage -> {
                field("tool"); field(message.id); field(message.toolName); field(message.result)
                val visible = message.modelResult ?: modelToolResultText(message.toolName, message.result)
                field(if (visible == null) "raw" else "projected")
                if (visible != null) field(visible)
                message.images
            }
        }
        field(images.size.toString())
        for (image in images) { field(image.mimeType); field(image.path) }
    }
    return digest.digest()
}
