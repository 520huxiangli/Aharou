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
        "dependency-management" to "检查 Gradle 依赖",
        "task-completion-audit" to "检查一下还有哪些没做完",
        "test-verification" to "补回归测试",
        "cross-session-review" to "复核一下另一个会话",
        "security-and-privacy" to "做一次安全审查",
        "git-workflow" to "帮我提交一下代码",
        "browser-automation" to "打开这个网页看看"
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

    @Test fun naturalFollowUpsSelectOnlyRelatedRules() {
        fun selected(text: String) = rules.filter { it.content in render(text) }.map { it.name }.toSet()
        assertEquals(setOf("task-completion-audit", "cross-session-review"), selected("再复核一下另一个会话，有没有全部做完"))
        assertEquals(setOf("task-completion-audit"), selected("这个任务是不是还没做完"))
        assertEquals(setOf("large-task-execution"), selected("上次子代理中断了，继续做"))
        assertEquals(setOf("large-task-execution"), selected("从断点继续"))
        assertEquals(setOf("code-review"), selected("看看这个 PR 有没有问题"))
        assertEquals(setOf("code-review"), selected("帮我看看数据有没有丢失"))
        assertEquals(setOf("code-review"), selected("看看这个按钮界面能不能改一下"))
        assertEquals(setOf("code-review"), selected("同步使用指南"))
        assertEquals(setOf("debugging-workflow"), selected("帮我看看这个接口为什么404"))
        assertEquals(setOf("performance-optimization"), selected("帮我查一下卡顿"))
        assertEquals(setOf("performance-optimization"), selected("这个改动对性能有没有影响"))
        assertEquals(setOf("test-verification"), selected("不要改界面，只跑单测"))
        assertEquals(setOf("security-and-privacy"), selected("排查一下路径穿越和凭据泄漏"))
        assertEquals(setOf("debugging-workflow"), selected("修一下这个崩溃"))
        assertEquals(setOf("debugging-workflow"), selected("帮我看看这个报错"))
        assertEquals(setOf("debugging-workflow"), selected("这个 bug 修好了吗"))
        assertEquals(setOf("performance-optimization"), selected("帮我看看这个页面为什么卡"))
        assertEquals(setOf("security-and-privacy"), selected("看看有没有安全问题"))
        assertEquals(setOf("security-and-privacy"), selected("检查一下权限"))
        assertEquals(setOf("code-review"), selected("这段代码有没有问题"))
        assertEquals(setOf("code-review"), selected("检查一下并发"))
        assertEquals(setOf("test-verification"), selected("帮我把测试跑一下"))
        assertEquals(setOf("large-task-execution"), selected("从上次的地方继续"))
        assertEquals(setOf("large-task-execution"), selected("把剩下的活儿干完"))
        assertEquals(setOf("git-workflow"), selected("帮我提交一下代码"))
        assertEquals(setOf("browser-automation"), selected("打开这个链接看看"))
        assertEquals(setOf("browser-automation"), selected("提交表单"))
        assertEquals(setOf("test-verification"), selected("要不要跑单测"))
        assertEquals(setOf("test-verification"), selected("用不用补回归测试"))
        assertEquals(emptySet<String>(), selected("看看内置提示词要不要改"))
        assertEquals(emptySet<String>(), selected("昨晚那个会还没开完吗"))
        assertEquals(emptySet<String>(), selected("不需要检查文档"))
        assertEquals(emptySet<String>(), selected("不用跑单测"))
        assertEquals(emptySet<String>(), selected("继续"))
    }

    @Test fun newRulesRespectQuotesNegationAndOverrides() {
        for ((name, request) in tasks.entries.drop(8)) {
            val entry = RuleEntry(name, "摘要", "项目覆盖", overridden = true)
            assertTrue("项目覆盖" in requireNotNull(TaskRuleMatcher.renderMatchedBodies(listOf(entry), request)))
            assertNull(TaskRuleMatcher.renderMatchedBodies(listOf(entry.copy(enabled = false)), request))
            for (text in listOf("不要$request", "例如$request", "“$request”", "> $request", "~~~\n$request\n~~~")) {
                assertNull(text, TaskRuleMatcher.renderMatchedBodies(rules, text))
            }
        }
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
        val expanded = PromptVars.expand("$variable $variable", mapOf(variable to text))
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
