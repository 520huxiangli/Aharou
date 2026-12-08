package com.aharou.feature.plugin.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** `contributes.sessions[].handlers` 声明外部会话源对应的 runtime handler 名称。 */
data class PluginExternalSessionHandlersRef(
    val refresh: String? = null,
    /** 必填：按游标拉取历史消息分页。 */
    val readMessages: String,
    val createSession: String? = null,
    val deleteSession: String? = null,
    val renameSession: String? = null,
    val pinSession: String? = null,
    /** 可选：打开会话后按稳定消息 ID upsert 订阅远端增量；缺省时只保留历史分页。 */
    val watchMessages: String? = null,
    /** 可选：按历史消息附件身份分块读取只读字节；未声明时历史附件保持文本降级。 */
    val readAttachment: String? = null
)

/** `contributes.sessions[]` 声明一个插件提供的外部会话源。 */
data class PluginExternalSessionRef(
    val id: String,
    val title: LocalizedText,
    val description: LocalizedText,
    val handlers: PluginExternalSessionHandlersRef
)

/**
 * `contributes.sessions` 的读取。
 *
 * 与其它贡献一致：未知字段只记诊断不阻断，`description` 缺省为空文案；结构性错误
 * （缺 `id` / `title` / `readMessages`、类型不对、ID 重复）只丢掉该条，其余条目与插件
 * 其它能力照常可用——外部会话源是增量能力，不该因为一条坏声明让整个插件装不上。
 */
internal class PluginExternalSessionContributionReader(
    private val localId: Regex,
    private val handlerName: Regex,
    private val onError: (PluginErrorCode, String) -> Unit,
    private val parseLocalized: (JsonElement, String, Int) -> LocalizedText?
) {
    private fun invalid(path: String) = onError(PluginErrorCode.FIELD_INVALID, path)

    private fun missing(path: String) = onError(PluginErrorCode.FIELD_MISSING, path)

    private fun JsonElement.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** 缺省视为空列表；只有数组本身不合法（非数组、条数超限）才整段拒绝。 */
    fun readSessions(raw: JsonElement?, path: String): List<PluginExternalSessionRef>? {
        if (raw == null) return emptyList()
        val array = raw as? JsonArray ?: return null.also { invalid(path) }
        if (array.size > MAX_SESSIONS) return null.also { invalid(path) }
        val result = mutableListOf<PluginExternalSessionRef>()
        array.forEachIndexed { index, element ->
            val itemPath = "$path[$index]"
            val item = element as? JsonObject
            if (item == null) {
                invalid(itemPath)
                return@forEachIndexed
            }
            item.keys.filter { it !in SESSION_KEYS }.forEach {
                onError(PluginErrorCode.UNSUPPORTED_FIELD, "$itemPath.$it")
            }
            var valid = true
            val id = item["id"]?.stringOrNull()?.takeIf { localId.matches(it) }
            if (id == null) {
                invalid("$itemPath.id")
                valid = false
            }
            val title = item["title"]?.let { parseLocalized(it, "$itemPath.title", MAX_NAME) }
            if (title == null) {
                invalid("$itemPath.title")
                valid = false
            }
            val descriptionRaw = item["description"]
            val description = if (descriptionRaw == null) {
                LocalizedText.single("")
            } else {
                parseLocalized(descriptionRaw, "$itemPath.description", MAX_DESCRIPTION)
            }
            if (descriptionRaw != null && description == null) valid = false
            val handlers = readHandlers(item["handlers"], "$itemPath.handlers")
            if (handlers == null) valid = false
            if (!valid || id == null || title == null || description == null || handlers == null) {
                return@forEachIndexed
            }
            if (result.any { it.id == id }) {
                onError(PluginErrorCode.DUPLICATE_ID, "$itemPath.id")
                return@forEachIndexed
            }
            result += PluginExternalSessionRef(id, title, description, handlers)
        }
        return result
    }

    private fun readHandlers(raw: JsonElement?, path: String): PluginExternalSessionHandlersRef? {
        if (raw == null) {
            missing(path)
            return null
        }
        val obj = raw as? JsonObject ?: return null.also { invalid(path) }
        obj.keys.filter { it !in HANDLER_KEYS }.forEach {
            onError(PluginErrorCode.UNSUPPORTED_FIELD, "$path.$it")
        }
        var valid = true

        /** 可选 handler：缺省不报错；出现但空串或非法则记为无效。 */
        fun optional(key: String): String? {
            val element = obj[key] ?: return null
            val value = element.stringOrNull()?.trim()?.takeIf { handlerName.matches(it) }
            if (value == null) {
                invalid("$path.$key")
                valid = false
            }
            return value
        }

        val readMessagesRaw = obj["readMessages"]
        val readMessages = readMessagesRaw?.stringOrNull()?.trim()?.takeIf { handlerName.matches(it) }
        if (readMessages == null) {
            if (readMessagesRaw == null) missing("$path.readMessages") else invalid("$path.readMessages")
            valid = false
        }
        val refresh = optional("refresh")
        val createSession = optional("createSession")
        val deleteSession = optional("deleteSession")
        val renameSession = optional("renameSession")
        val pinSession = optional("pinSession")
        val watchMessages = optional("watchMessages")
        val readAttachment = optional("readAttachment")
        if (!valid || readMessages == null) return null
        return PluginExternalSessionHandlersRef(
            refresh = refresh,
            readMessages = readMessages,
            createSession = createSession,
            deleteSession = deleteSession,
            renameSession = renameSession,
            pinSession = pinSession,
            watchMessages = watchMessages,
            readAttachment = readAttachment
        )
    }

    private companion object {
        const val MAX_SESSIONS = 32
        const val MAX_NAME = 80
        const val MAX_DESCRIPTION = 600

        val SESSION_KEYS = setOf("id", "title", "description", "handlers")
        val HANDLER_KEYS = setOf(
            "refresh", "readMessages", "createSession", "deleteSession", "renameSession", "pinSession",
            "watchMessages", "readAttachment"
        )
    }
}
