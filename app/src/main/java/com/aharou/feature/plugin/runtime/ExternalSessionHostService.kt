package com.aharou.feature.plugin.runtime

import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginExternalSessionRef
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.pluginContributionName
import com.aharou.feature.plugin.domain.session.ExternalSessionSummary
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 插件进程侧写外部会话状态的宿主入口（`host.sessions.upsert` / `remove` / `replaceAll` /
 * `setLoading` / `setError` / `setThinking`）。
 *
 * 与 [ExternalSessionService] 的分工：那边由宿主驱动插件（刷新、读历史、会话增删改），
 * 这边是插件主动把远端会话列表推进 [ExternalSessionStore]。两条路都先校验来源归属，
 * 插件只能写自己清单里声明过的会话源。
 */
@Singleton
class ExternalSessionHostService @Inject constructor(
    private val pluginManager: PluginManager,
    private val store: ExternalSessionStore
) {

    fun upsert(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val items = parseSummaries(plugin, source, params)
        store.upsert(pluginId, source.ref.id, items)
        return buildJsonObject {
            put("ok", true)
            put("count", items.size)
        }
    }

    fun remove(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val ids = parseSessionIds(params, source.key)
        store.remove(pluginId, source.ref.id, ids)
        return buildJsonObject {
            put("ok", true)
            put("count", ids.size)
        }
    }

    fun replaceAll(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val items = parseSummaries(plugin, source, params)
        store.replaceAll(pluginId, source.ref.id, items)
        return buildJsonObject {
            put("ok", true)
            put("count", items.size)
        }
    }

    fun setLoading(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val loading = (params["loading"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: throw PluginHostException("PARAM_INVALID", "loading must be a boolean")
        store.setLoading(pluginId, source.ref.id, loading)
        return buildJsonObject { put("ok", true) }
    }

    fun setError(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val error = when (val raw = params["error"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (raw.isString) raw.content.trim().takeIf { it.isNotEmpty() } else null
            else -> throw PluginHostException("PARAM_INVALID", "error must be a string or null")
        }
        store.setError(pluginId, source.ref.id, error)
        return buildJsonObject { put("ok", true) }
    }

    fun setThinking(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, source) = requireOwnedSource(pluginId, params)
        ensureSourcePresent(plugin, source)
        val rawSessionId = (params["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw PluginHostException("PARAM_INVALID", "sessionId is required")
        val prefix = "${source.key}|"
        val sessionId = if (rawSessionId.startsWith(prefix)) rawSessionId.removePrefix(prefix) else rawSessionId
        val visible = (params["visible"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            ?: throw PluginHostException("PARAM_INVALID", "visible must be a boolean")
        val text = when (val raw = params["text"]) {
            null, JsonNull -> ""
            is JsonPrimitive -> if (raw.isString) raw.content else ""
            else -> throw PluginHostException("PARAM_INVALID", "text must be a string or null")
        }
        if (!visible) {
            store.clearThinking(ExternalSessionSummary.compositeId(source.key, sessionId))
        } else {
            // 与上游一致：空白正文仍然要有思考态，面板靠它决定是否显示指示器。
            store.setThinking(source.key, sessionId, text.ifBlank { THINKING_PLACEHOLDER })
        }
        return buildJsonObject { put("ok", true) }
    }

    /** 已归属校验的来源：[ref] 是清单里的声明，[key] 是 `pluginId:localId` 的贡献名。 */
    private data class OwnedSource(val ref: PluginExternalSessionRef, val key: String)

    /**
     * 插件只能写自己声明过的来源：先验插件激活，再按 manifest 的 `contributes.sessions`
     * 反查 `sourceId` / `sourceKey`，别家的来源一律以 `SESSION_SOURCE_NOT_FOUND` 拒绝。
     */
    private fun requireOwnedSource(
        pluginId: String,
        params: JsonObject
    ): Pair<InstalledPlugin, OwnedSource> {
        pluginManager.ensureLoaded()
        val plugin = pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
        val manifest = plugin.manifest
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin manifest is not readable: $pluginId")
        val rawSource = (params["sourceId"] ?: params["sourceKey"]).stringOrNull()
            ?: throw PluginHostException("PARAM_MISSING", "missing parameter: sourceId")
        val ref = manifest.sessions.firstOrNull { candidate ->
            candidate.id == rawSource || pluginContributionName(pluginId, candidate.id) == rawSource
        } ?: throw PluginHostException(
            "SESSION_SOURCE_NOT_FOUND",
            "session source does not belong to plugin $pluginId: $rawSource"
        )
        return plugin to OwnedSource(ref, pluginContributionName(pluginId, ref.id))
    }

    private fun ensureSourcePresent(plugin: InstalledPlugin, source: OwnedSource) {
        val languageTag = Locale.getDefault().toLanguageTag()
        val pluginName = plugin.manifest?.name?.resolve(languageTag)?.takeIf { it.isNotBlank() }
            ?: plugin.id
        val sourceTitle = source.ref.title.resolve(languageTag).ifBlank { source.ref.id }
        store.ensureSource(
            pluginId = plugin.id,
            pluginName = pluginName,
            sourceKey = source.key,
            title = sourceTitle
        )
    }

    private fun parseSummaries(
        plugin: InstalledPlugin,
        source: OwnedSource,
        params: JsonObject
    ): List<ExternalSessionSummary> {
        val rawArray = (params["sessions"] ?: params["items"]) as? JsonArray
            ?: throw PluginHostException("PARAM_INVALID", "sessions must be an array")
        if (rawArray.size > MAX_ITEMS) {
            throw PluginHostException("PARAM_INVALID", "too many session items (max $MAX_ITEMS)")
        }
        val languageTag = Locale.getDefault().toLanguageTag()
        val manifest = plugin.manifest
        val pluginName = manifest?.name?.resolve(languageTag)?.takeIf { it.isNotBlank() } ?: plugin.id
        val sourceTitle = source.ref.title.resolve(languageTag).ifBlank { source.ref.id }
        return rawArray.mapIndexed { index, element ->
            val obj = element as? JsonObject
                ?: throw PluginHostException("PARAM_INVALID", "sessions[$index] must be an object")
            ExternalSessionService.parseSummaryObject(
                obj = obj,
                index = index,
                sourceKey = source.key,
                sourceTitle = sourceTitle,
                pluginId = plugin.id,
                pluginName = pluginName,
                pluginVersion = manifest?.version?.toString().orEmpty()
            )
        }
    }

    private fun parseSessionIds(params: JsonObject, sourceKey: String): List<String> {
        val rawArray = (params["sessionIds"] ?: params["ids"]) as? JsonArray
            ?: throw PluginHostException("PARAM_INVALID", "sessionIds must be an array")
        if (rawArray.size > MAX_ITEMS) {
            throw PluginHostException("PARAM_INVALID", "too many sessionIds (max $MAX_ITEMS)")
        }
        val prefix = "$sourceKey|"
        return rawArray.mapIndexed { index, element ->
            val raw = (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw PluginHostException("PARAM_INVALID", "sessionIds[$index] must be a non-empty string")
            if (raw.startsWith(prefix)) raw.removePrefix(prefix) else raw
        }
    }

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val MAX_ITEMS = 500
        const val THINKING_PLACEHOLDER = "Thinking…"
    }
}
