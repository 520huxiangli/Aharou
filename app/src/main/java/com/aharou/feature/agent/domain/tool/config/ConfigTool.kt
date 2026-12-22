package com.aharou.feature.agent.domain.tool.config

import android.content.Context
import com.aharou.core.config.ConfigAccess
import com.aharou.core.config.confirm.ConfigAutoApprovePolicy
import com.aharou.core.config.confirm.ConfigConfirmationGate
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigRisk
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.maskedForDisplay
import com.aharou.core.config.audit.ConfigAuditActor
import com.aharou.core.config.audit.ConfigAuditEntry
import com.aharou.core.config.audit.ConfigAuditLog
import com.aharou.core.config.audit.ConfigAuditStatus
import com.aharou.core.config.confirm.ConfirmOutcome
import com.aharou.core.config.confirm.PendingConfigChange
import com.aharou.core.config.confirm.PendingConfigChangeItem
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.ConfigSessionMemoryFields
import com.aharou.feature.agent.data.ConfigSessionSuggestionFields
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Inject

internal fun JsonObjectBuilder.putConfigReadValue(path: String, value: ConfigValue, sensitive: Boolean) {
    put("value", value.maskedForDisplay(sensitive).jsonString())
    if (!sensitive) return
    put("sensitive", true)
    // 只写字段的 reader 可能返回说明文字，不能把它当成已配置。
    if (value !is ConfigValue.Str || !path.startsWith("providers.")) return
    when (path.substringAfterLast('.')) {
        "api_key", "proxy_password" -> put("configured", value.value.isNotBlank())
        "api_keys" -> put("configured", value.value.lineSequence().any { it.substringBefore('|').isNotBlank() })
    }
}

/**
 * 配置通道工具（自 上游项目 的 minis-config 移植 · Aharou 版）。
 *
 * 让 Agent 读写「Aharou 自身设置」：list 列字段 / get 读值 / set 写值。
 * set 全流程：模式校验 → 最多 120 秒的确认弹窗（用户批）→ 生效并落审计（可回滚）。
 * AUTO 模式下非敏感字段的修改不再弹窗（由 [com.aharou.core.config.confirm.ConfigAutoApprovePolicy]
 * 在闸门入队前自动批准，审计里标 auto-approved）；敏感字段与 reveal 照旧得用户点头。
 * 注：人格 SOUL.md 与记忆等外置文件（容器内 /root/.aharou/ 目录）无需本工具，文件与 shell 可直接读写。
 */
class ConfigTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val modelTest: ConfigModelTestAction,
    private val sessionSuggestions: ConfigSessionSuggestionFields,
    private val sessionMemory: ConfigSessionMemoryFields,
) : AgentTool() {

    private companion object {
        const val TAG = "ConfigTool"

        /** `logs` 动作默认返回多少行；日志文件可达 5MB，不夹上限会直接冲爆上下文。 */
        const val DEFAULT_LOG_LINES = 200
        const val MAX_LOG_LINES = 2_000

        /** 审计行标记：这条记录来自「读取明文」而不是「修改」，值一律留打码。 */
        const val CAPTION_REVEAL = "reveal"

        /** 未弹窗的来源说明：普通会话里用户亲自点的，AUTO 模式下非敏感修改自动放行。 */
        const val NOTE_USER_CONFIRMED = "（用户已确认）"
        const val NOTE_AUTO_APPROVED = "（AUTO 模式已自动批准，未弹确认）"

        /** PLAN 模式下安全放行的只读配置动作；reveal（读明文）与 test_model（发外部请求）仍按写/敏感处理。 */
        val READ_ONLY_ACTIONS = setOf("list", "get", "logs")

        init {
            // AUTO 模式的自动批准策略装到闸门上（幂等，类加载时即生效）。
            // AIEditorApp 已顶到 1000 行门禁，放不进启动注入处；这里挂在工具的类加载上，
            // 而 config 工具必然在任何 requestConfirmation 之前被实例化。
            ConfigAutoApprovePolicy.install()
        }
    }

    override val name = "config"

    override val description =
        "读写 Aharou 自身设置（配置通道）。action=list 列出可配字段；action=get 读字段（path）；" +
            "action=reveal 读取字段明文（path）：敏感字段（如 API Key）平时只回打码值，读真值必须弹确认面板、用户同意后才返回，并写审计；非敏感字段与 get 相同；" +
            "action=set 修改字段（path + value，value 为 JSON 编码，如 \"🦊\"、\"zh\"、true）；" +
            "action=add 在集合下新增一项（path=集合名、value=新项 JSON）；action=remove 删除集合下的一项（path=集合名、id）。" +
            "action=test_model 测试已配置模型（provider_id、model），会发送极短请求、可能计费，不修改配置、不返回凭据；" +
            "action=logs 读应用日志（只读）；date=yyyy-MM-dd（缺省今天，只保留最近 7 天）、query=关键词过滤、limit=最多返回行数（默认 $DEFAULT_LOG_LINES）均可选。" +
            "set/add/remove 与 reveal 都要确认：AUTO 模式下非敏感字段的修改直接生效（不弹窗，审计里标 auto-approved），" +
            "敏感字段（密钥 / 密码 / 凭据）与集合的增删、以及 reveal 读明文一律照旧弹确认面板；用户同意后才生效，并写审计、可回滚。"

    override val capabilities = setOf(ToolCapability.MODIFY_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        return if (action in READ_ONLY_ACTIONS) {
            setOf(ToolCapability.READ_AGENT_CONFIG)
        } else {
            capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            "action", ParameterType.STRING, "操作类型：list / get / reveal / set / add / remove / logs / test_model", true,
            enum = listOf("list", "get", "reveal", "set", "add", "remove", "logs", "test_model"),
        ),
        "provider_id" to ToolParameter("provider_id", ParameterType.STRING, "test_model：已配置的供应商ID", false),
        "model" to ToolParameter("model", ParameterType.STRING, "test_model：待测试的模型名", false),
        "path" to ToolParameter("path", ParameterType.STRING, "字段路径，如 soul.name；add/remove 时为集合名，如 providers", false),
        "value" to ToolParameter("value", ParameterType.STRING, "set 的目标值 / add 的新项（JSON 编码）", false),
        "id" to ToolParameter("id", ParameterType.STRING, "remove 时集合内要删除的子项 id", false),
        "date" to ToolParameter("date", ParameterType.STRING, "logs：要读的日期，yyyy-MM-dd，缺省今天", false),
        "query" to ToolParameter("query", ParameterType.STRING, "logs：关键词过滤，大小写不敏感；空则不过滤", false),
        "limit" to ToolParameter("limit", ParameterType.STRING, "logs：最多返回多少行，默认 $DEFAULT_LOG_LINES，上限 $MAX_LOG_LINES（尾部优先）", false),
    )

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult =
        executeInternal(args, autoMode = context.mode == AgentMode.AUTO, caller = context)

    /** 无上下文的兜底路径（正常不会走到）：拿不到会话模式，一律按「必须人工确认」处理。 */
    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        executeInternal(args, autoMode = false)

    private suspend fun executeInternal(args: Map<String, JsonElement>, autoMode: Boolean, caller: AgentContext? = null): ToolResult {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            ?: return ToolResult.Error("缺少 action（list / get / set）", "MISSING_ACTION")
        val path = (args["path"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        return try {
            val registry = ConfigRegistry.get()
            val memoryPath = path == sessionMemory.basePath || path.startsWith("${sessionMemory.basePath}.")
            val suggestionPath = path == sessionSuggestions.basePath || path.startsWith("${sessionSuggestions.basePath}.")
            val scopedPath = memoryPath || suggestionPath
            val sessionFields = buildList {
                if (action == "list" || suggestionPath) addAll(sessionSuggestions.forCaller(caller))
                if (action == "list" || memoryPath) addAll(sessionMemory.forCaller(caller))
            }
            val sessionField = sessionFields.firstOrNull { it.path == path }
            if (scopedPath && (sessionField?.path != path || action !in setOf("get", "set", "reveal"))) {
                return ToolResult.Error("该字段仅可在所属会话中读写；请用 list 查看当前可用字段", "UNKNOWN_PATH")
            }
            when (action) {
                "test_model" -> modelTest.execute(args)
                "list" -> listFields(registry, sessionFields)
                "get" -> getField(registry, path, sessionField)
                "reveal" -> revealField(registry, path, sessionField)
                "set" -> {
                    val raw = (args["value"] as? JsonPrimitive)?.contentOrNull
                        ?: return ToolResult.Error("set 需要 value（JSON 编码）", "MISSING_VALUE")
                    setField(registry, path, raw, autoMode, sessionField)
                }
                "add" -> {
                    val raw = (args["value"] as? JsonPrimitive)?.contentOrNull
                    addChild(registry, path, raw, autoMode, caller)
                }
                "remove" -> {
                    val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    removeChild(registry, path, id, autoMode)
                }
                "logs" -> readLogs(
                    date = (args["date"] as? JsonPrimitive)?.contentOrNull,
                    query = (args["query"] as? JsonPrimitive)?.contentOrNull,
                    limit = (args["limit"] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()
                        ?: DEFAULT_LOG_LINES,
                )
                else -> ToolResult.Error("不支持的 action：$action", "INVALID_ACTION")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            FileLogger.e(TAG, "config tool failed: ${e.message}", e)
            ToolResult.Error("配置操作失败：${e.message}")
        }
    }

    /**
     * 读应用日志。只读动作，不弹确认也不写审计——跟 list / get 同待遇。
     *
     * 为什么要走通道而不是让 AI 自己读文件：日志落在应用的外私目录，容器里根本看不见；
     * 而读文件的就是 App 自己，不需要 root / Shizuku。
     */
    private fun readLogs(date: String?, query: String?, limit: Int): ToolResult {
        val take = limit.coerceIn(1, MAX_LOG_LINES)
        val read = FileLogger.readLogTail(date, query, take)
            ?: return ToolResult.Error(
                "没有这份日志（日期用 yyyy-MM-dd，只保留最近 7 天）",
                "LOG_NOT_FOUND",
            )
        val header = buildString {
            append(read.fileName).append("：共 ").append(read.totalLines).append(" 行")
            if (read.matchedLines != read.totalLines) {
                append("，命中 ").append(read.matchedLines).append(" 行")
            }
            append("，返回尾部 ").append(read.returnedLines).append(" 行")
            if (read.returnedLines < read.matchedLines) {
                append("（更早的没返回：加 query 缩小范围，或调大 limit）")
            }
        }
        return ToolResult.Success(buildJsonObject { put("result", "$header\n\n${read.text}") })
    }

    private fun listFields(registry: ConfigRegistry, sessionFields: List<ConfigField>): ToolResult {
        val sb = StringBuilder("可用配置字段：\n")
        for (topic in registry.topics()) {
            if (topic == sessionSuggestions.basePath || topic == sessionMemory.basePath) {
                val visible = sessionFields.filter { it.path.startsWith("$topic.") }
                if (visible.isNotEmpty()) {
                    sb.append("· $topic\n")
                    visible.forEach { sb.append("  - ${it.path}（${it.displayName}）\n") }
                }
                continue
            }
            val fields = registry.fields(topic).filter { it.access != ConfigAccess.HIDDEN }
            if (fields.isEmpty()) {
                // 空集合仍要列出来，否则使用者会以为这类配置不存在。
                if (registry.collection(topic) != null) {
                    sb.append("· ").append(topic).append("（空，暂无子项，可用 add 新增）\n")
                }
                continue
            }
            sb.append("· ").append(topic).append('\n')
            for (f in fields) {
                sb.append("  - ").append(f.path).append("（").append(f.displayName).append("）")
                if (f.access != ConfigAccess.READWRITE) sb.append(" [只读]")
                sb.append('\n')
            }
        }
        return ToolResult.Success(buildJsonObject { put("result", sb.toString().trim()) })
    }

    /** 供工具输出用的显式类型名，弥补 JSON 字面量看不出类型的短板。 */
    private fun ConfigSchema.typeName(): String = when (this) {
        ConfigSchema.Bool -> "boolean"
        is ConfigSchema.Int -> "integer"
        is ConfigSchema.Double -> "number"
        is ConfigSchema.Str -> "string"
        is ConfigSchema.StrEnum -> "string（枚举：${cases.joinToString("/")}）"
        ConfigSchema.Path -> "path"
        is ConfigSchema.Optional -> "optional(${inner.typeName()})"
        is ConfigSchema.Array -> "array(${inner.typeName()})"
        ConfigSchema.Json -> "json"
    }

    private fun getField(registry: ConfigRegistry, path: String, sessionField: ConfigField?): ToolResult {
        if (path.isBlank()) return ToolResult.Error("需要 path", "MISSING_PATH")
        val field = sessionField ?: registry.resolveField(path)
        if (field == null) {
            // 集合本身不是字段，但能被 get：返回子项 id 列表，供继续解析
            // `<集合名>.<id>.<子字段>`。
            val coll = registry.collection(path)
            if (coll != null) {
                return ToolResult.Success(buildJsonObject {
                    put("path", path)
                    put("displayName", coll.displayName)
                    put("kind", "collection")
                    put("children", coll.childIds().joinToString(","))
                    put("description", coll.description)
                })
            }
            // 集合里的一条记录（`<集合名>.<id>`）本身也不是字段：回这一条的全部子字段，
            // 免得只能靠 list 逐条猜叶子路径。敏感子字段同样只给打码值。
            registry.collectionRecord(path)?.let { (recordColl, id) ->
                val children = recordColl.fields(forId = id)
                    .filter { it.access != ConfigAccess.HIDDEN }
                return ToolResult.Success(buildJsonObject {
                    put("path", path)
                    put("displayName", "${recordColl.displayName}[$id]")
                    put("kind", "record")
                    put("fields", buildJsonArray {
                        children.forEach { child ->
                            add(buildJsonObject {
                                put("path", child.path)
                                put("displayName", child.displayName)
                                put("type", child.valueSchema.typeName())
                                put("access", child.access.name)
                                putConfigReadValue(child.path, child.read(), child.risk == ConfigRisk.SENSITIVE)
                            })
                        }
                    })
                })
            }
            return ToolResult.Error("未知字段：$path（先用 action=list 看看）", "UNKNOWN_PATH")
        }
        if (field.access == ConfigAccess.HIDDEN) {
            return ToolResult.Error("该字段不可读：$path", "HIDDEN_FIELD")
        }
        val value = field.read()
        val sensitive = field.risk == ConfigRisk.SENSITIVE
        return ToolResult.Success(buildJsonObject {
            put("path", field.path)
            put("displayName", field.displayName)
            // value 是 JSON 字面量（字符串带引号、布尔裸文本），单看 value 容易
            // 误判类型，所以额外回一个显式类型名。
            put("type", field.valueSchema.typeName())
            putConfigReadValue(field.path, value, sensitive)
        })
    }

    /**
     * 读字段明文。敏感字段必须过确认门：返回值会进模型上下文、随对话发给模型服务商，
     * 所以真值回传前要让用户看见「要给谁、拿去干什么」并点头。非敏感字段直接返回，不必多问一次。
     *
     * 审计只记打码值 + 行为标记（不落明文）：审计库本身不该成为第二处明文副本。
     *
     * 用户批准后的结果标上 [ToolResult.Success.plaintextApproved]：返回值随后会经过
     * [com.aharou.feature.vault.redactWith]，标记让那次脱敏跳过——否则凭据库里存过的值
     * 会被替换成 `[REDACTED:NAME]`，用户批了也拿不到。标记只在敏感字段经确认面板放行这一条
     * 路径上置位：get / list / logs / set 的返回值仍照旧脱敏。
     */
    private suspend fun revealField(registry: ConfigRegistry, path: String, sessionField: ConfigField?): ToolResult {
        if (path.isBlank()) return ToolResult.Error("需要 path", "MISSING_PATH")
        val field = sessionField ?: registry.resolveField(path)
            ?: return ToolResult.Error("未知字段：$path（reveal 只支持具体字段，集合请先用 get）", "UNKNOWN_PATH")
        if (field.access == ConfigAccess.HIDDEN) {
            return ToolResult.Error("该字段不可读：$path", "HIDDEN_FIELD")
        }
        val value = field.read()
        if (field.risk != ConfigRisk.SENSITIVE) {
            return ToolResult.Success(buildJsonObject {
                put("path", field.path)
                put("value", value.jsonString())
                put("sensitive", false)
            })
        }
        val masked = value.maskedForDisplay(true)
        val item = PendingConfigChangeItem(
            displayName = field.displayName,
            path = field.path,
            oldDisplay = preview(masked),
            newDisplay = "（明文将返回给 AI，并随这次对话发给模型服务商）",
            verb = "读取",
            risk = field.risk,
        )
        val change = PendingConfigChange(
            items = listOf(item),
            caption = "Aharou 想读取这项设置的明文",
            // 读明文属于敏感动作，AUTO 模式不代用户点头。
            alwaysConfirm = true,
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change)) {
            is ConfirmOutcome.Approved -> {
                appendAudit(field, masked, masked, ConfigAuditStatus.APPLIED, System.currentTimeMillis(), CAPTION_REVEAL)
                ToolResult.Success(
                    data = buildJsonObject {
                        put("path", field.path)
                        put("value", value.jsonString())
                        put("sensitive", true)
                    },
                    plaintextApproved = true,
                )
            }
            ConfirmOutcome.Rejected -> {
                appendAudit(field, masked, masked, ConfigAuditStatus.REJECTED, null, CAPTION_REVEAL)
                ToolResult.Error("用户驳回了这次读取：${field.path}", "USER_REJECTED")
            }
            ConfirmOutcome.TimedOut -> {
                appendAudit(field, masked, masked, ConfigAuditStatus.TIMEOUT, null, CAPTION_REVEAL)
                ToolResult.Error("确认超时（120 秒），未读取：${field.path}", "CONFIRM_TIMEOUT")
            }
        }
    }

    private suspend fun setField(registry: ConfigRegistry, path: String, rawValue: String, autoMode: Boolean, sessionField: ConfigField?): ToolResult {
        if (path.isBlank()) return ToolResult.Error("需要 path", "MISSING_PATH")
        val field = sessionField ?: registry.resolveField(path)
            ?: return ToolResult.Error("未知字段：$path", "UNKNOWN_PATH")
        if (field.access != ConfigAccess.READWRITE) {
            return ToolResult.Error("字段不可写（${field.access.name}）：$path", "NOT_WRITABLE")
        }
        val parsed = ConfigValue.decode(rawValue)
            ?: return ToolResult.Error("value 不是合法 JSON：$rawValue", "BAD_JSON")
        field.valueSchema.validate(parsed)
        val old = field.read()
        val vpnValue = path == "network.vpn_select" ||
            path == "network.vpn_test_delay" ||
            path == "network.vpn_active_id"
        val displayOld = if (vpnValue) ConfigValue.Str("••• (VPN value omitted)") else old
        val displayNew = if (vpnValue) ConfigValue.Str("••• (VPN value omitted)") else parsed

        val sensitive = field.risk == ConfigRisk.SENSITIVE
        val item = PendingConfigChangeItem(
            displayName = field.displayName,
            path = field.path,
            oldDisplay = preview(displayOld.maskedForDisplay(sensitive)),
            // VPN 节点等输入可能携带地址或认证信息，确认面板只显示省略标记。
            newDisplay = preview(displayNew),
            verb = "修改",
            risk = field.risk,
        )
        val change = PendingConfigChange(
            items = listOf(item),
            caption = "Aharou 想修改自己的设置",
            alwaysConfirm = path.startsWith("${sessionMemory.basePath}."),
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change, autoMode)) {
            is ConfirmOutcome.Approved -> {
                field.write(parsed)
                appendAudit(
                    field, displayOld, displayNew, ConfigAuditStatus.APPLIED, System.currentTimeMillis(),
                    if (outcome.auto) ConfigConfirmationGate.AUTO_APPROVE_CAPTION else null,
                )
                ToolResult.Success(buildJsonObject {
                    put("message", "已修改 ${field.path}${approvalNote(outcome.auto)}")
                    put("value", displayNew.jsonString())
                })
            }
            ConfirmOutcome.Rejected -> {
                appendAudit(field, displayOld, displayNew, ConfigAuditStatus.REJECTED, null)
                ToolResult.Error("用户驳回了这次修改：${field.path}", "USER_REJECTED")
            }
            ConfirmOutcome.TimedOut -> {
                appendAudit(field, displayOld, displayNew, ConfigAuditStatus.TIMEOUT, null)
                ToolResult.Error("确认超时（120 秒），修改未生效：${field.path}", "CONFIRM_TIMEOUT")
            }
        }
    }

    private fun preview(v: ConfigValue): String {
        val s = v.jsonString()
        return if (s.length <= 80) s else s.take(77) + "…"
    }

    /** 工具结果里的批准来源：用户亲自点的，还是 AUTO 模式下自动放行的。 */
    private fun approvalNote(auto: Boolean): String =
        if (auto) NOTE_AUTO_APPROVED else NOTE_USER_CONFIRMED

    /**
     * 在集合下新增一项。payload 走 [ConfigValue.redactingSecrets] 后进确认弹窗：
     * 真实（未打码）的值仍传给集合的 add() 落盘，只有给用户看的副本被遮住。
     */
    private suspend fun addChild(
        registry: ConfigRegistry,
        basePath: String,
        rawPayload: String?,
        autoMode: Boolean,
        caller: AgentContext?,
    ): ToolResult {
        if (basePath.isBlank()) return ToolResult.Error("需要 path（集合名，如 providers）", "MISSING_PATH")
        val coll = registry.collection(basePath)
            ?: return ToolResult.Error("未知集合：$basePath（先用 action=list 看看）", "UNKNOWN_COLLECTION")
        if (!coll.addable) return ToolResult.Error("该集合不可新增：$basePath", "NOT_ADDABLE")
        val payload = rawPayload?.let { ConfigValue.decode(it) }
            ?: return ToolResult.Error("add 需要 value（新项的 JSON）", "MISSING_VALUE")
        coll.addPayloadSchema.validate(payload)

        val vpnCollection = basePath == "network.vpn_profiles"
        val display = if (vpnCollection) "••• (VPN source omitted)" else payload.redactingSecrets().jsonString()
        val item = PendingConfigChangeItem(
            displayName = coll.displayName,
            path = basePath,
            oldDisplay = "—",
            newDisplay = preview(ConfigValue.Str(display)),
            verb = "新增",
            risk = if (vpnCollection) ConfigRisk.SENSITIVE else if (autoMode && !ConfigAutoApprovePolicy.isSensitivePath(basePath)) {
                ConfigRisk.NORMAL
            } else {
                coll.risk
            },
        )
        val change = PendingConfigChange(
            items = listOf(item),
            caption = "Aharou 想新增一项${coll.displayName}",
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change, autoMode)) {
            is ConfirmOutcome.Approved -> {
                val newId = if (vpnCollection) {
                    val proxyFields = coll as? com.aharou.feature.settings.data.ConfigProxyFields
                        ?: return ToolResult.Error("VPN 配置集合不可用", "UNKNOWN_COLLECTION")
                    proxyFields.add(payload, caller?.projectRoot)
                } else {
                    coll.add(payload)
                }
                if (vpnCollection) appendCollectionAudit(basePath, newId, ConfigAuditStatus.APPLIED, System.currentTimeMillis())
                ToolResult.Success(buildJsonObject {
                    put("message", "已在 $basePath 新增一项${approvalNote(outcome.auto)}")
                    put("id", newId)
                })
            }
            ConfirmOutcome.Rejected -> {
                if (vpnCollection) appendCollectionAudit(basePath, "", ConfigAuditStatus.REJECTED, null)
                ToolResult.Error("用户驳回了这次新增：$basePath", "USER_REJECTED")
            }
            ConfirmOutcome.TimedOut -> {
                if (vpnCollection) appendCollectionAudit(basePath, "", ConfigAuditStatus.TIMEOUT, null)
                ToolResult.Error("确认超时（120 秒），未新增：$basePath", "CONFIRM_TIMEOUT")
            }
        }
    }

    /** 删除集合下的一项（按 id）。
     *
     * 与 set/add 不同，这里不写审计行——审计表以「字段路径 old→new」为粒度，
     * 而删除的是一整条结构化记录，用同一形状记录反而会误导（见 [ConfigCollection] 首段说明）。
     */
    private suspend fun removeChild(registry: ConfigRegistry, basePath: String, id: String, autoMode: Boolean): ToolResult {
        if (basePath.isBlank()) return ToolResult.Error("需要 path（集合名，如 providers）", "MISSING_PATH")
        if (id.isBlank()) return ToolResult.Error("remove 需要 id", "MISSING_ID")
        val coll = registry.collection(basePath)
            ?: return ToolResult.Error("未知集合：$basePath（先用 action=list 看看）", "UNKNOWN_COLLECTION")
        if (!coll.removable) return ToolResult.Error("该集合不可删除：$basePath", "NOT_REMOVABLE")
        if (id !in coll.childIds()) {
            return ToolResult.Error("集合 $basePath 下没有 id=$id（先用 action=get 看子项）", "UNKNOWN_CHILD")
        }

        val item = PendingConfigChangeItem(
            displayName = coll.displayName,
            path = "$basePath.$id",
            oldDisplay = preview(ConfigValue.Str(id)),
            newDisplay = "（已删除）",
            verb = "删除",
            // 同 addChild：AUTO 模式下删集合项也不弹（否则远程协助彻底用不了）
            risk = if (basePath == "network.vpn_profiles") ConfigRisk.SENSITIVE else if (autoMode && !ConfigAutoApprovePolicy.isSensitivePath("$basePath.$id")) {
                ConfigRisk.NORMAL
            } else {
                coll.risk
            },
        )
        val change = PendingConfigChange(
            items = listOf(item),
            caption = "Aharou 想删除一项${coll.displayName}",
        )
        return when (val outcome = ConfigConfirmationGate.requestConfirmation(change, autoMode)) {
            is ConfirmOutcome.Approved -> {
                coll.remove(id)
                if (basePath == "network.vpn_profiles") {
                    appendCollectionAudit(basePath, id, ConfigAuditStatus.APPLIED, System.currentTimeMillis())
                }
                ToolResult.Success(buildJsonObject {
                    put("message", "已从 $basePath 删除 $id${approvalNote(outcome.auto)}")
                })
            }
            ConfirmOutcome.Rejected -> {
                if (basePath == "network.vpn_profiles") appendCollectionAudit(basePath, id, ConfigAuditStatus.REJECTED, null)
                ToolResult.Error("用户驳回了这次删除：$basePath.$id", "USER_REJECTED")
            }
            ConfirmOutcome.TimedOut -> {
                if (basePath == "network.vpn_profiles") appendCollectionAudit(basePath, id, ConfigAuditStatus.TIMEOUT, null)
                ToolResult.Error("确认超时（120 秒），未删除：$basePath.$id", "CONFIRM_TIMEOUT")
            }
        }
    }

    private fun appendCollectionAudit(path: String, id: String, status: ConfigAuditStatus, confirmedAt: Long?) {
        runCatching {
            ConfigAuditLog.get().append(
                ConfigAuditEntry(
                    id = UUID.randomUUID().toString(),
                    at = System.currentTimeMillis(),
                    actor = ConfigAuditActor.AGENT,
                    sessionId = null,
                    scope = "network",
                    key = path,
                    oldValueJSON = if (id.isBlank()) "null" else "\"••• (hidden)\"",
                    newValueJSON = if (status == ConfigAuditStatus.APPLIED && id.isNotBlank()) "\"••• (hidden)\"" else "null",
                    confirmedAt = confirmedAt,
                    status = status,
                    revertOf = null,
                    caption = "VPN 配置集合操作；来源内容未记录",
                ),
            )
        }
    }

    private fun appendAudit(
        field: ConfigField,
        old: ConfigValue,
        new: ConfigValue,
        status: ConfigAuditStatus,
        confirmedAt: Long?,
        caption: String? = null,
    ) {
        runCatching {
            ConfigAuditLog.get().append(
                ConfigAuditEntry(
                    id = UUID.randomUUID().toString(),
                    at = System.currentTimeMillis(),
                    actor = ConfigAuditActor.AGENT,
                    sessionId = null,
                    scope = field.scope.ifBlank { field.path.substringBefore('.') },
                    key = field.path,
                    oldValueJSON = old.jsonString(),
                    newValueJSON = new.jsonString(),
                    confirmedAt = confirmedAt,
                    status = status,
                    revertOf = null,
                    caption = caption,
                ),
            )
        }
    }
}
