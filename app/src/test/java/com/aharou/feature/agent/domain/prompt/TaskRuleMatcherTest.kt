package com.aharou.feature.agent.domain.prompt

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.rule.RuleRepository.RuleEntry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.toTransportString
import com.aharou.feature.agent.domain.workflow.compactLoadedRules
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class TaskRuleMatcherTest {
    private val tasks = mapOf(
        "code-exploration" to "分析这个项目",
        "debugging-workflow" to "帮我修复启动闪退",
        "context-efficiency" to "减少 Token 消耗",
        "multi-agent-coordination" to "让子代理并行调研",
        "large-task-execution" to "分阶段迁移数据库",
        "code-review" to "帮我审查这段代码",
        "performance-optimization" to "优化软件性能",
        "dependency-management" to "检查 Gradle 依赖"
    )
    private val rules = tasks.keys.map { RuleEntry(it, "摘要", "正文-$it") }
    private fun render(text: String) = requireNotNull(TaskRuleMatcher.render(rules, text))

    @Test fun selectsOnlyTheRelevantBodyAndDoesNotCarryItAcrossTurns() {
        for ((name, request) in tasks) {
            val prompt = render(request)
            assertEquals(listOf(name), rules.filter { it.content in prompt }.map { it.name })
        }
        assertTrue("正文-code-review" in render("Review this PR"))
        assertFalse("正文-" in render("谢谢"))
    }

    @Test fun ignoresQuotedNegativeAndExampleText() {
        for (text in listOf("", "不要修复闪退", "什么是代码审查？", "打一个 Debug 包", "> 检查依赖",
            "翻译“优化软件性能”", "`分析这个项目`", "```txt\n修复闪退\n```")) {
            assertFalse(text, TaskRuleMatcher.LOADED_HEADER in render(text))
        }
        val prompt = render("不用审查代码，帮我修复闪退")
        assertFalse("正文-code-review" in prompt)
        assertTrue("正文-debugging-workflow" in prompt)
    }

    @Test fun enabledOverridesAndManualRulesRespectTheirBoundaries() {
        val entry = RuleEntry("code-review", "新摘要", "覆盖正文", overridden = true)
        val manual = RuleEntry("manual", "另一个摘要", "自建正文", userDefined = true)
        val off = entry.copy(enabled = false)
        assertNull(TaskRuleMatcher.render(listOf(off), "审查代码"))
        val prompt = requireNotNull(TaskRuleMatcher.render(listOf(entry, manual), "审查代码"))
        assertTrue(entry.content in prompt)
        assertTrue(manual.description in prompt)
        assertFalse(manual.content in prompt)
        assertFalse("code-review" in requireNotNull(TaskRuleMatcher.render(listOf(off, manual), "审查代码")))
    }

    @Test fun repeatedIntentsSharedBodiesAndVariablesRenderOnce() {
        val shared = rules.map { it.copy(content = "shared-body") }
        val text = requireNotNull(TaskRuleMatcher.render(shared, "审查代码，修复闪退，再审查代码"))
        assertTrue("code-review" in text.substringAfter(TaskRuleMatcher.LOADED_HEADER))
        assertTrue("debugging-workflow" in text.substringAfter(TaskRuleMatcher.LOADED_HEADER))
        val variable = PromptVars.RULES_VAR
        val expanded = MemoryPromptRenderer.expandOnce("$variable $variable", variable, text)
        assertEquals(2, expanded.split("shared-body").size)
    }

    @Test fun onlyUnchangedSuccessfulVisibleRuleResultsAreFolded() {
        val rule = rules.first()
        val prompt = render(tasks.getValue(rule.name))
        val raw = ToolResult.Success(JsonPrimitive(rule.content)).toTransportString()
        val result = AgentMessage.ToolResultMessage("id", "loadRule", raw)
        val original = listOf(result)
        val folded = compactLoadedRules(original, prompt).single() as AgentMessage.ToolResultMessage
        assertNotNull(folded.modelResult)
        assertNull(result.modelResult)
        assertEquals(raw, folded.result)
        assertSame(original, compactLoadedRules(original, render("你好")))
        assertSame(original, compactLoadedRules(original, prompt.replace(rule.content, "新版正文")))
        for (other in listOf(result.copy(result = raw.dropLast(1) + ",\"notifications\":[{}]}"),
            result.copy(toolName = "readFile"), result.copy(result = "invalid"), result.copy(modelResult = "old"))) {
            assertSame(other, compactLoadedRules(listOf(other), prompt).single())
        }
    }
}
