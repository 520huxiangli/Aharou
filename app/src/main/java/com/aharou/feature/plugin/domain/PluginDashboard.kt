package com.aharou.feature.plugin.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class PluginDashboardRef(
    val id: String,
    val title: LocalizedText,
    val handler: String,
    val refreshOn: List<String> = emptyList()
) {
    fun refreshesOn(reason: String) = reason in refreshOn.ifEmpty { DEFAULT_REFRESH }
}

private val DEFAULT_REFRESH = listOf("session", "done", "manual", "button")
private val REFRESH_REASONS = DEFAULT_REFRESH + "llm"
private const val MAX_DASHBOARDS = 2
private val DASHBOARD_FIELDS = setOf("id", "title", "handler", "refreshOn")

internal fun readPluginDashboards(
    raw: JsonElement?,
    error: (PluginErrorCode, String) -> Unit,
    parseTitle: (JsonElement, String) -> LocalizedText?
): List<PluginDashboardRef> {
    if (raw == null) return emptyList()
    val path = "contributes.dashboards"
    fun invalid(field: String) = error(PluginErrorCode.FIELD_INVALID, field)
    fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (raw !is JsonArray || raw.size > MAX_DASHBOARDS) return emptyList<PluginDashboardRef>().also { invalid(path) }
    val ids = mutableSetOf<String>()
    return raw.mapIndexedNotNull { index, element ->
        val field = "$path[$index]"
        val obj = element as? JsonObject ?: return@mapIndexedNotNull null.also { invalid(field) }
        obj.keys.filterNot { it in DASHBOARD_FIELDS }.forEach { error(PluginErrorCode.UNSUPPORTED_FIELD, "$field.$it") }
        val id = obj["id"].text()?.takeIf { PluginManifestParser.LOCAL_ID.matches(it) }
        val title = obj["title"]?.let { parseTitle(it, "$field.title") }
        val handler = obj["handler"].text()?.trim()?.takeIf { PluginManifestParser.HANDLER_NAME.matches(it) }
        if (id == null) invalid("$field.id")
        if (title == null && "title" !in obj) invalid("$field.title")
        if (handler == null) invalid("$field.handler")
        val reasons = mutableListOf<String>()
        val refresh = obj["refreshOn"]
        if (refresh != null && refresh !is JsonArray) invalid("$field.refreshOn")
        (refresh as? JsonArray)?.forEachIndexed { i, item ->
            val reason = item.text()?.trim()?.lowercase()
            if (reason == null || reason !in REFRESH_REASONS || reason in reasons) invalid("$field.refreshOn[$i]")
            else reasons += reason
        }
        if (id == null || title == null || handler == null) return@mapIndexedNotNull null
        if (!ids.add(id)) error(PluginErrorCode.DUPLICATE_ID, "$path.$id")
        PluginDashboardRef(id, title, handler, reasons)
    }
}
