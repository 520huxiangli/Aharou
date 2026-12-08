package com.aharou.feature.plugin.runtime

import com.aharou.core.util.FileLogger
import com.aharou.feature.plugin.domain.PluginHook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 一条占位符还原：[token] 是原始正文里完整出现的占位符，[text] 是插件给出的显示文本。 */
data class ChatPlaceholderReplacement(val token: String, val text: String)

/**
 * 多插件聊天占位符的解析与还原。
 *
 * 插件在请求/结果里把真实内容换成 `{{AICODE_REDACT:<pluginId>:<opaqueId>}}`，消息收发或显示前
 * 再由各自的 `chat.message.display` hook 还原。宿主只认 token 里写明的 owner：每个插件只能还原
 * 自己的 token，多个插件各自拿到同一份原文、互相看不到对方结果，因此不会串台。
 *
 * 合并顺序按 pluginId 排序，与插件安装顺序、hook 返回顺序无关；同一条 token 被给出不同文本时
 * 保持原文，宁可不还原也不让后到的结果覆盖先到的。还原只对原文做一次扫描，替换文本里即使再出现
 * 占位符也不会二次展开。
 *
 * 解析失败只让出错的那个插件这一轮不生效，调用方继续用原文——占位符是展示优化，不能拦住消息。
 */
object PluginChatPlaceholderResolver {

    /** 声明还原 hook 的事件名，与上游 `chat.message.display` 保持一致。 */
    const val EVENT = "chat.message.display"

    /** 单条消息的输入与输出字符上限；超出保持原文，避免把大段正文送进插件或撑爆气泡。 */
    const val MAX_CHARS = 32 * 1024

    /** 单个插件一次返回的还原条数上限，避免无界数组占用。 */
    const val MAX_REPLACEMENTS_PER_PLUGIN = 256

    /** 还原挂在消息收发路径上：单个插件 2 秒，排队加调用总共最多 3 秒。 */
    const val HOOK_TIMEOUT_MS = 2_000L
    const val TOTAL_TIMEOUT_MS = 3_000L

    private const val TAG = "PluginPlaceholder"

    /** 同一时刻只处理一条消息，避免可见多条消息一起把插件进程占满。 */
    private val mutex = Mutex()

    /**
     * 宿主约定的占位符：`{{AICODE_REDACT:<pluginId>:<opaqueId>}}`。
     * pluginId 与清单 ID 同规则（两段小写标识），opaqueId 为 1-64 位 ASCII 字母、数字、下划线或连字符。
     */
    private val TOKEN = Regex(
        "\\{\\{AICODE_REDACT:([a-z][a-z0-9-]{0,31}\\.[a-z][a-z0-9-]{0,31}):[A-Za-z0-9_-]{1,64}\\}\\}"
    )

    /** 合法占位符的 owner pluginId；格式不完整或不在约定范围内时为 null。 */
    fun tokenOwner(token: String): String? = TOKEN.matchEntire(token)?.groupValues?.get(1)

    /** 原文中出现过的合法占位符 owner 集合（按出现顺序）；用于只调用相关插件。 */
    fun tokenOwners(text: String): Set<String> {
        val owners = LinkedHashSet<String>()
        for (match in TOKEN.findAll(text)) owners += match.groupValues[1]
        return owners
    }

    /**
     * 多插件还原入口：只调用原文里出现其 token 的插件，每个插件拿到同一份原始正文、互不串联。
     *
     * [targets] 负责按 owner 过滤出仍生效的 hook，[invoke] 复用宿主现有的 hook 调用通道（并发额度、
     * 熔断、超时都在那一层），[isActive] 在落地前复核 hook 是否仍在生效。单个插件失败、超时或
     * 返回格式错误只跳过它自己；整体超时或异常返回 null，由调用方保持原文。
     */
    suspend fun transform(
        sessionId: String,
        messageId: String,
        text: String,
        targets: suspend (Set<String>) -> List<Pair<String, PluginHook>>,
        invoke: suspend (PluginHook, String, JsonObject, Long) -> JsonElement?,
        isActive: (PluginHook) -> Boolean
    ): String? {
        if (sessionId.isBlank() || text.isBlank() || text.length > MAX_CHARS) return null
        val owners = tokenOwners(text)
        if (owners.isEmpty()) return null
        return try {
            withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
                mutex.withLock {
                    val hooks = targets(owners)
                    if (hooks.isEmpty()) return@withLock null
                    val deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS
                    val results = coroutineScope {
                        hooks.map { (version, hook) ->
                            async {
                                val remaining = deadline - System.currentTimeMillis()
                                if (remaining <= 0L) return@async null
                                // 每个插件单独限时：一个 handler 挂起不能拖到总预算、吞掉其他插件的结果。
                                val timeoutMs = minOf(HOOK_TIMEOUT_MS, remaining)
                                try {
                                    val result = invoke(
                                        hook,
                                        version,
                                        buildJsonObject {
                                            put("sessionId", sessionId)
                                            put("messageId", messageId)
                                            put("text", text)
                                        },
                                        timeoutMs
                                    ) ?: return@async null
                                    parse(hook.pluginId, result)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    FileLogger.w(
                                        TAG,
                                        "插件还原失败: ${hook.pluginId}/${hook.localId} (${e.javaClass.simpleName})"
                                    )
                                    null
                                }
                            }
                        }.awaitAll()
                    }
                    val valid = ArrayList<Pair<String, List<ChatPlaceholderReplacement>>>(hooks.size)
                    hooks.forEachIndexed { index, (_, hook) ->
                        val parsed = results[index] ?: return@forEachIndexed
                        if (parsed.isEmpty()) return@forEachIndexed
                        // 调用期间插件被停用/卸载时，旧结果不能再应用到消息上。
                        if (!isActive(hook)) return@forEachIndexed
                        valid += hook.pluginId to parsed
                    }
                    resolve(text, valid)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "插件还原失败: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * 校验单个插件的 hook 返回值：只接受 `{ replacements: [{ token, text }] }`。
     *
     * token 必须属于该插件自己，替换文本必须是纯文本且总量有界；任何一条不合法就整批丢弃，
     * 只跳过这个插件。`logs` 等额外字段一律忽略，不会进入宿主日志。
     */
    fun parse(pluginId: String, result: JsonElement): List<ChatPlaceholderReplacement>? {
        val obj = result as? JsonObject ?: return null
        val array = obj["replacements"] as? JsonArray ?: return null
        if (array.size > MAX_REPLACEMENTS_PER_PLUGIN) return null
        val parsed = ArrayList<ChatPlaceholderReplacement>(array.size)
        var totalChars = 0
        for (element in array) {
            val item = element as? JsonObject ?: return null
            val token = item.stringField("token") ?: return null
            if (tokenOwner(token) != pluginId) return null
            val text = item.stringField("text") ?: return null
            if (!isPlainText(text)) return null
            totalChars += text.length
            if (totalChars > MAX_CHARS) return null
            parsed += ChatPlaceholderReplacement(token, text)
        }
        return parsed
    }

    /**
     * 合并多个插件的还原结果并应用到原文；没有任何实际替换时返回 null，由调用方保持原文。
     *
     * [outputs] 每项是 `(pluginId, 该插件的还原列表)`。owner 与插件不一致、原文里没出现、
     * 或与别的插件给出不同文本的 token 都不会被替换。
     */
    fun resolve(
        text: String,
        outputs: List<Pair<String, List<ChatPlaceholderReplacement>>>
    ): String? {
        if (text.isEmpty() || text.length > MAX_CHARS || outputs.isEmpty()) return null
        val replacements = LinkedHashMap<String, String>()
        val conflicted = HashSet<String>()
        outputs.sortedBy { (pluginId, _) -> pluginId }.forEach { (pluginId, list) ->
            for (replacement in list) {
                val token = replacement.token
                if (token in conflicted) continue
                if (tokenOwner(token) != pluginId) continue
                if (!text.contains(token)) continue
                val existing = replacements[token]
                when {
                    existing == null -> replacements[token] = replacement.text
                    existing != replacement.text -> {
                        replacements.remove(token)
                        conflicted += token
                    }
                }
            }
        }
        return apply(text, replacements)
    }

    /** 只对原始正文做一次扫描并替换其中出现的键；替换结果超过上限时返回 null。 */
    fun apply(text: String, replacements: Map<String, String>): String? {
        if (replacements.isEmpty()) return null
        val output = StringBuilder(text.length)
        var last = 0
        var replaced = false
        for (match in TOKEN.findAll(text)) {
            val value = replacements[match.value] ?: continue
            output.append(text, last, match.range.first)
            output.append(value)
            last = match.range.last + 1
            replaced = true
            if (output.length > MAX_CHARS) return null
        }
        if (!replaced) return null
        output.append(text, last, text.length)
        if (output.length > MAX_CHARS) return null
        return output.toString()
    }

    private fun isPlainText(text: String): Boolean {
        if (text.length > MAX_CHARS) return false
        return text.none { char ->
            char == '\u0000' || (char.isISOControl() && char != '\n' && char != '\r' && char != '\t')
        }
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
