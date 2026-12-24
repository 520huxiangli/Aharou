package com.aharou.feature.settings.data

import com.aharou.core.config.ConfigAccess
import com.aharou.core.config.ConfigCollection
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigSchema
import com.aharou.core.config.ConfigValue
import com.aharou.core.config.fields.ClosureField
import com.aharou.feature.agent.domain.permission.PermissionDecision
import com.aharou.feature.agent.domain.permission.PermissionRule
import com.aharou.feature.agent.domain.permission.PermissionRulesRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * 工具授权规则 → config 通道。
 *
 * 项目规则必须绑定调用会话的工作区，不能在用户确认后再查前台工作区。
 *
 * 条目 id 用 `r0` / `r1`… 而不是紧凑格式 `Bash(git pull)`：pattern 里常有 `.`（`git config user.name`），
 * 直接当路径段会把 config 路径切碎。
 */
@Singleton
class ConfigPermissionFields @Inject constructor(
    private val rules: PermissionRulesRepository,
) {

    companion object {
        const val PROJECT_RULES = "permission.project_rules"
    }

    fun registerInto(registry: ConfigRegistry) {
        registry.register(RulesCollection(null))
        registry.register(RulesCollection(""))
    }

    internal fun forProject(projectRoot: String?): ConfigCollection? =
        projectRoot?.takeIf { it.isNotBlank() }?.let { RulesCollection(it) }

    // 注册表只保留无上下文的项目集合占位；字段与写操作由 ConfigTool 按调用者绑定。
    private inner class RulesCollection(private val projectRoot: String?) : ConfigCollection {
        override val basePath = if (projectRoot == null) "permission.rules" else PROJECT_RULES
        override val displayName = if (projectRoot == null) "工具授权规则（全局）" else "工具授权规则（当前项目）"
        override val description =
            "$displayName；子字段：tool / pattern / decision / expires_at。整工具禁用用 pattern=*、decision=DENY。" +
                "新增时传 {\"tool\":\"Bash\",\"pattern\":\"git pull\",\"decision\":\"ALLOW\"}；非 shell 工具 pattern 填 *。" +
                "decision 填 GATE 即门阀：每次执行都要用户点确认，不可记忆（默认的编译门阀就是 Bash + gradlew + GATE）。"
        override val addable = projectRoot != ""
        override val removable = projectRoot != ""

        private fun readRules(): List<PermissionRule> = when (projectRoot) {
            null -> runBlocking { rules.getGlobalRulesOnce() }
            "" -> emptyList()
            else -> runBlocking { rules.projectRulesFlow(projectRoot).first() }
        }

        private fun edit(mutate: (MutableList<PermissionRule>) -> Unit) {
            val saved = runBlocking {
                when (projectRoot) {
                    null -> rules.editGlobal(mutate)
                    "" -> throw ConfigError.PermissionDenied("没有绑定项目")
                    else -> rules.editProject(projectRoot, mutate)
                }
            }
            if (!saved) throw ConfigError.IoError("$displayName 写入失败，请检查授权文件")
        }

        override fun childIds(): List<String> = readRules().indices.map { "r$it" }

        override fun fields(forId: String): List<ConfigField> {
            val index = indexOf(forId) ?: return emptyList()
            val rule = readRules().getOrNull(index) ?: return emptyList()
            val label = rule.toCompact()
            return listOf(
                ClosureField(
                    path = "$basePath.$forId.tool",
                    displayName = "工具（$label）",
                    description = "工具名，如 Bash、readFile。要换工具请删掉这条重建。",
                    valueSchema = ConfigSchema.Str(),
                    access = ConfigAccess.READONLY,
                    revertable = false,
                    reader = { ConfigValue.Str(rule.toolName) },
                    writer = { throw ConfigError.PermissionDenied("工具名为只读字段，换工具请重建规则") },
                ),
                ClosureField(
                    path = "$basePath.$forId.pattern",
                    displayName = "匹配模式（$label）",
                    description = "shell 工具是命令前缀（`git pull` 只命中 git pull）；其它工具为 `*` 表示整个工具。",
                    valueSchema = ConfigSchema.Str(),
                    access = ConfigAccess.READONLY,
                    revertable = false,
                    reader = { ConfigValue.Str(rule.pattern) },
                    writer = { throw ConfigError.PermissionDenied("匹配模式为只读字段，改它请重建规则") },
                ),
                ClosureField(
                    path = "$basePath.$forId.decision",
                    displayName = "判定（$label）",
                    description = "ALLOW 直接放行；DENY 直接拒绝（DENY 跨作用域优先于 ALLOW）；GATE 门阀——每次都要用户确认，且不可记忆。",
                    valueSchema = ConfigSchema.Str(),
                    revertable = projectRoot == null,
                    reader = { ConfigValue.Str(rule.decision.name) },
                    writer = { v ->
                        val name = (v as? ConfigValue.Str)?.value?.uppercase()
                            ?: throw ConfigError.TypeMismatch("string")
                        val decision = PermissionDecision.entries.firstOrNull { it.name == name }
                            ?: throw ConfigError.InvalidValue("decision 只能是 ALLOW / DENY / GATE")
                        edit { current ->
                            if (current.getOrNull(index) != rule) throw ConfigError.InvalidValue("规则已变化，请重新读取")
                            current[index] = rule.copy(decision = decision)
                        }
                    },
                ),
                ClosureField(
                    path = "$basePath.$forId.expires_at",
                    displayName = "过期时刻（$label）",
                    description = "epoch 毫秒；空表示长期有效。临时授权的时效不从这里改。",
                    valueSchema = ConfigSchema.Str(),
                    access = ConfigAccess.READONLY,
                    revertable = false,
                    reader = { ConfigValue.Str(rule.expiresAt?.toString().orEmpty()) },
                    writer = { throw ConfigError.PermissionDenied("过期时刻为只读字段") },
                ),
            )
        }

        override fun add(payload: ConfigValue): String {
            val obj = (payload as? ConfigValue.Obj)?.value
                ?: throw ConfigError.InvalidValue("$basePath 的新项需为 JSON 对象")
            val tool = (obj["tool"] as? ConfigValue.Str)?.value?.trim()?.takeIf { it.isNotBlank() }
                ?: throw ConfigError.InvalidValue("缺少 tool（如 Bash）")
            val pattern = (obj["pattern"] as? ConfigValue.Str)?.value?.trim()
                ?.takeIf { it.isNotBlank() } ?: PermissionRule.WHOLE_TOOL
            val decisionName = (obj["decision"] as? ConfigValue.Str)?.value?.uppercase()
            val decision = decisionName?.let { name ->
                PermissionDecision.entries.firstOrNull { it.name == name }
                    ?: throw ConfigError.InvalidValue("decision 只能是 ALLOW / DENY / GATE")
            } ?: PermissionDecision.ALLOW
            val rule = PermissionRule(tool, pattern, decision)
            edit { if (rule !in it) it.add(rule) }
            val index = readRules().indexOf(rule)
            if (index < 0) throw ConfigError.InvalidValue("规则写入后未找到，请重新读取")
            return "r$index"
        }

        override fun remove(id: String) {
            val index = indexOf(id) ?: throw ConfigError.InvalidValue("无效 id：$id")
            val rule = readRules().getOrNull(index)
                ?: throw ConfigError.InvalidValue("规则不存在：$id")
            edit { current ->
                if (current.getOrNull(index) != rule) throw ConfigError.InvalidValue("规则已变化，请重新读取")
                current.removeAt(index)
            }
        }
    }

    private fun indexOf(forId: String): Int? =
        forId.removePrefix("r").toIntOrNull()?.takeIf { forId.startsWith("r") }
}
