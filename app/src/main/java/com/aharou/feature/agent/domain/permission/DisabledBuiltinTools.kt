package com.aharou.feature.agent.domain.permission

internal object DisabledBuiltinTools {
    // 工作流依赖这些入口；关闭 tool_search 还会连带使所有按需工具和 MCP 无法展开。
    private val required = setOf("readFile", "planMode", "goalStatus", "messageParent", "tool_search")

    fun canDisable(name: String): Boolean = name.isNotBlank() && name !in required &&
        !name.startsWith("mcp__") && !name.startsWith("plugin__")

    fun names(rules: List<PermissionRule>, now: Long = System.currentTimeMillis()): Set<String> =
        rules.mapNotNullTo(linkedSetOf()) { rule ->
            rule.toolName.takeIf {
                rule.decision == PermissionDecision.DENY && rule.pattern == PermissionRule.WHOLE_TOOL &&
                    !rule.isExpired(now) && canDisable(it)
            }
        }

    suspend fun setDisabled(
        repository: PermissionRulesRepository,
        projectPath: String?,
        name: String,
        disabled: Boolean,
    ): Boolean {
        if (!canDisable(name) || projectPath?.isBlank() == true) return false
        val deny = PermissionRule(name, PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        val change: (MutableList<PermissionRule>) -> Unit = { rules ->
            if (disabled) {
                if (deny !in rules) rules.add(deny)
            } else {
                rules.removeAll { it.toolName == name && it.pattern == deny.pattern && it.decision == deny.decision }
            }
        }
        return if (projectPath == null) repository.editGlobal(change) else repository.editProject(projectPath, change)
    }
}
