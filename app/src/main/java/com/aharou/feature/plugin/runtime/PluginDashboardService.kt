package com.aharou.feature.plugin.runtime

import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.agent.data.local.dao.SessionDashboardUsage
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.LocalizedText
import com.aharou.feature.plugin.domain.PluginDashboardRef
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginUiSlots
import com.aharou.feature.settings.domain.model.AdaptiveCardElement
import com.aharou.feature.settings.domain.model.AdaptiveCardRoot
import com.aharou.feature.settings.domain.model.ColumnElement
import com.aharou.feature.settings.domain.model.ColumnSetElement
import com.aharou.feature.settings.domain.model.ContainerElement
import com.aharou.feature.settings.domain.model.DashboardContext
import com.aharou.feature.settings.domain.model.FlowRowElement
import com.aharou.feature.settings.domain.model.InputNumberElement
import com.aharou.feature.settings.domain.model.InputTextElement
import com.aharou.feature.settings.domain.model.RowElement
import com.aharou.feature.settings.domain.model.ScrollRowElement
import com.aharou.feature.settings.domain.model.TabElement
import com.aharou.feature.settings.domain.model.TabSetElement
import com.aharou.feature.settings.domain.service.ProviderDashboardRunner
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class PluginPanelTarget(
    val pluginId: String,
    val revision: String,
    val localId: String,
    val title: LocalizedText,
    val handler: String,
    val dashboard: PluginDashboardRef? = null,
    val icon: String = "",
    val confirm: Boolean = false
)

internal fun InstalledPlugin.panelTargets(): List<PluginPanelTarget> {
    if (!isActive || content.runtime == null) return emptyList()
    val revision = record.installRevision ?: "${record.installedAt}:${record.manifestSha256}"
    return buildList {
        manifest?.dashboards.orEmpty().forEach { ref ->
            add(PluginPanelTarget(id, revision, ref.id, ref.title, ref.handler, dashboard = ref))
        }
        content.uiEntries.filter { it.slot == PluginUiSlots.CHAT_INPUT_TOOLBAR }.forEach { entry ->
            val handler = entry.handler ?: return@forEach
            add(PluginPanelTarget(id, revision, entry.localId, entry.title, handler, icon = entry.icon, confirm = entry.confirm))
        }
    }
}

internal data class PluginPanelResult(val card: AdaptiveCardRoot?, val message: String?)

internal class PluginDashboardService @Inject constructor(
    private val manager: PluginManager,
    private val runtime: PluginRuntimeManager,
    private val calls: LlmCallRecordDao
) {
    val targets = manager.plugins.map { plugins -> plugins.flatMap { it.panelTargets() } }.distinctUntilChanged()

    fun observeCalls(sessionId: String) = calls.observeLastCallId(sessionId).distinctUntilChanged()

    suspend fun invoke(
        target: PluginPanelTarget,
        context: DashboardContext,
        actionId: String?,
        card: AdaptiveCardRoot?,
        inputs: Map<String, String>
    ): PluginPanelResult = withContext(Dispatchers.IO) {
        val usage = if (target.dashboard != null) calls.getSessionDashboardUsage(context.sessionId) else null
        val form = if (actionId != null) requireNotNull(card).panelFormValues(inputs) else null
        val args = panelArguments(target, context, usage, actionId, form)
        // 表单渲染之后插件可能已被停用或同版本重装，不能把旧表单交给新的处理器。
        val plugin = manager.plugins.value.first { it.id == target.pluginId && target in it.panelTargets() }
        val raw = runtime.invoke(
            pluginId = plugin.id,
            version = plugin.record.version,
            runtime = requireNotNull(plugin.content.runtime),
            handler = target.handler,
            args = args,
            method = if (target.dashboard == null) "ui.invoke" else "dashboard.invoke",
            timeoutMs = if (target.dashboard != null && actionId == null) 15_000L else 30_000L
        )
        check(manager.plugins.value.any { it.id == target.pluginId && target in it.panelTargets() })
        parsePanelResult(raw, toolbar = target.dashboard == null)
    }
}

internal fun parsePanelResult(raw: JsonElement, toolbar: Boolean): PluginPanelResult {
    val text = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: raw.toString()
    require(text.toByteArray().size <= 1024 * 1024)
    val obj = if (raw is JsonObject) raw else Json.parseToJsonElement(text) as? JsonObject
    val message = (obj?.get("message") as? JsonPrimitive)?.contentOrNull
    val value = if (toolbar && obj?.containsKey("card") == true) obj["card"] as? JsonObject else obj
    if (toolbar && (value?.get("type") as? JsonPrimitive)?.content != "AdaptiveCard") {
        require(obj != null && "card" !in obj)
        return PluginPanelResult(null, message)
    }
    val card = ProviderDashboardRunner.parseDashboardJson(value?.toString() ?: text).card
    require(card.compact != null || card.body.isNotEmpty())
    return PluginPanelResult(card, message)
}

internal fun AdaptiveCardRoot.panelFormValues(inputs: Map<String, String>): JsonObject = buildJsonObject {
    // 只回传当前卡片仍声明的字段；未触碰的输入框也要提交屏幕上的初值。
    fun visit(node: AdaptiveCardElement) {
        when (node) {
            is InputTextElement -> put(node.id, inputs[node.id] ?: node.value)
            is InputNumberElement -> {
                val text = inputs[node.id] ?: node.value
                val number = text.toLongOrNull() ?: text.toDoubleOrNull()?.takeIf { it.isFinite() }
                put(node.id, if (number != null) JsonPrimitive(number) else JsonPrimitive(text))
            }
            is ColumnSetElement -> node.columns.forEach(::visit)
            is ColumnElement -> node.items.forEach(::visit)
            is ContainerElement -> node.items.forEach(::visit)
            is RowElement -> node.items.forEach(::visit)
            is FlowRowElement -> node.items.forEach(::visit)
            is ScrollRowElement -> node.items.forEach(::visit)
            is TabSetElement -> node.tabs.forEach(::visit)
            is TabElement -> node.items.forEach(::visit)
            else -> Unit
        }
    }
    compact?.let(::visit)
    body.forEach(::visit)
}

internal fun panelArguments(
    target: PluginPanelTarget,
    context: DashboardContext,
    usage: SessionDashboardUsage?,
    actionId: String?,
    form: JsonObject?
): JsonObject = buildJsonObject {
    if (target.dashboard != null) {
        put("kind", if (actionId == null) "render" else "action")
        put("id", target.localId)
        put("context", context.panelContext(requireNotNull(usage)))
    } else {
        put("entryId", target.localId)
        put("slot", PluginUiSlots.CHAT_INPUT_TOOLBAR)
        put("sessionId", context.sessionId)
    }
    if (actionId != null) {
        requireNotNull(form)
        require(form.toString().toByteArray().size <= 256 * 1024)
        put("kind", "action")
        put("action", buildJsonObject { put("id", actionId) })
        put("formValues", form)
    }
}

// 不序列化整个脚本上下文，避免把其他面板的输入或按钮内容传给插件。
private fun DashboardContext.panelContext(usage: SessionDashboardUsage) = buildJsonObject {
    put("model", model)
    put("workspacePath", workspacePath)
    put("workspaceName", workspaceName)
    put("sessionId", sessionId)
    put("lastInputTokens", usage.lastInputTokens ?: lastInputTokens)
    put("lastOutputTokens", usage.lastOutputTokens ?: lastOutputTokens)
    put("lastCachedTokens", usage.lastCachedTokens ?: lastCachedTokens)
    put("totalInputTokens", totalInputTokens)
    put("totalOutputTokens", totalOutputTokens)
    put("totalCachedTokens", usage.totalCachedTokens)
    put("callCount", usage.callCount)
    put("modelDurationMillis", usage.modelDurationMillis)
    put("avgTtfbMillis", usage.avgTtfbMillis ?: 0.0)
    put("outputTokensPerSecond", usage.outputTokensPerSecond ?: 0.0)
    put("contextUsedTokens", contextUsedTokens)
    put("contextLimitTokens", contextLimitTokens)
    put("userTurnCount", usage.userTurnCount)
    put("modelContextTokens", modelContextTokens)
    put("modelMaxInputTokens", modelMaxInputTokens)
    put("modelMaxOutputTokens", modelMaxOutputTokens)
    put("modelInputCostUsdPerM", modelInputCostUsdPerM)
    put("modelOutputCostUsdPerM", modelOutputCostUsdPerM)
    put("modelCacheReadCostUsdPerM", modelCacheReadCostUsdPerM)
    put("modelSupportsTools", modelSupportsTools)
    put("modelSupportsVision", modelSupportsVision)
    put("modelSupportsReasoning", modelSupportsReasoning)
    put("messageCount", usage.messageCount)
    put("agentState", agentState)
    put("sessionMode", sessionMode)
    put("reasoningEffort", reasoningEffort)
    put("refreshReason", refreshReason)
}
