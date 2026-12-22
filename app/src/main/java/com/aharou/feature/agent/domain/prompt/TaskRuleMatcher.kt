package com.aharou.feature.agent.domain.prompt

import com.aharou.feature.agent.domain.rule.RuleRepository.RuleEntry

internal object TaskRuleMatcher {
    private val triggers = mapOf(
        "code-exploration" to Regex("(?:分析|梳理|理解|熟悉|介绍|看懂).{0,10}(?:项目|仓库|代码库|架构|源码)|(?:追踪|梳理|分析|理清).{0,8}调用链|\\b(?:explore|explain|map) (?:this |the )?(?:codebase|repository|architecture)\\b"),
        "debugging-workflow" to Regex("(?:修复|排查|定位|解决|调试|分析).{0,12}(?:闪退|崩溃|报错|异常|故障|死锁|bug|crash|anr)|(?:闪退|崩溃|报错).{0,6}(?:原因|怎么修|怎么解决)|\\b(?:debug|diagnose|fix) (?:this |the |a )?(?:bug|crash|error|failure)\\b"),
        "context-efficiency" to Regex("上下文(?:过长|超限|溢出|爆了)|(?:压缩|优化|精简|管理).{0,6}(?:上下文|长会话)|(?:减少|降低|节省).{0,6}(?:token|重复读取)|\\b(?:reduce token usage|context overflow|compress context)\\b"),
        "multi-agent-coordination" to Regex("(?:派发|派出|分配|调用|启用|使用|安排|让).{0,6}(?:子代理|多个代理|多代理|多智能体)|(?:多代理|子代理|多智能体).{0,6}(?:并行|协作|分工)|并行(?:调研|审查)|\\b(?:delegate to|use|spawn) (?:multiple )?sub-?agents?\\b"),
        "large-task-execution" to Regex("跨模块.{0,6}(?:重构|迁移|改造)|(?:重构|迁移).{0,5}整个项目|分阶段.{0,6}(?:执行|实施|迁移|重构)|拆解.{0,4}(?:大型|复杂)任务|从断点继续|\\b(?:multi-stage migration|cross-module refactor)\\b"),
        "code-review" to Regex("代码(?:审查|评审|走查|review)|(?:审查|评审|审一下|review).{0,10}(?:代码|改动|变更|提交|合并请求|pr\\b|diff)|\\b(?:code review|review (?:this |the )?(?:pr|patch|code|diff|changes|pull request))\\b"),
        "performance-optimization" to Regex("(?:优化|提高|提升|分析|排查|解决|降低|减少|改善).{0,12}(?:性能|卡顿|流畅|掉帧|延迟|耗时|内存占用|耗电|响应速度)|性能(?:优化|瓶颈|分析)|\\b(?:optimi[sz]e (?:performance|latency)|performance optimization|reduce latency)\\b"),
        "dependency-management" to Regex("(?:升级|更新|检查|排查|解决|梳理).{0,10}(?:依赖|版本冲突)|依赖(?:冲突|升级|版本不兼容)|\\b(?:(?:update|upgrade|check) dependencies|dependency conflicts?)\\b")
    )
    private val clauses = Regex("[，。！？；,;!?]+")
    private val quoted = Regex("`[^`]*`|“[^”]*”|「[^」]*」|\"[^\"]*\"")
    private val skip = Regex("不要|不需要|不用|无需|别再|暂不|先别|禁止|不是要|什么是|是什么意思|举例|例如|翻译|改写句子|\\b(?:do not|don't|what is|example)\\b")

    private fun matches(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        val selected = mutableSetOf<String>()
        var fence: String? = null
        for (line in text.lineSequence()) {
            val plain = line.trim()
            if (fence != null) {
                if (plain.startsWith(fence)) fence = null
                continue
            }
            if (plain.startsWith("```") || plain.startsWith("~~~")) {
                fence = plain.take(3)
                continue
            }
            if (plain.isEmpty() || plain.startsWith('>')) continue
            for (part in clauses.split(quoted.replace(plain, " ").lowercase())) {
                if (part.isBlank() || skip.containsMatchIn(part)) continue
                for ((name, pattern) in triggers) {
                    if (name !in selected && pattern.containsMatchIn(part)) selected.add(name)
                }
            }
        }
        return selected
    }

    fun containsBody(prompt: String, body: String): Boolean = "]\n$body\n[/规则]" in prompt

    const val LOADED_HEADER = "本轮已加载的规则无需重复调用 `loadRule`，其他规则仍可按需读取。"

    /** 静态规则清单（放进 system prompt，不随当轮用户输入变化，保住前缀缓存）。 */
    fun renderIndexOnly(rules: List<RuleEntry>): String? {
        val enabled = rules.filter { it.enabled }
        if (enabled.isEmpty()) return null
        return buildString {
            append("按需规则 (rules)（名称: 何时使用）：")
            for (rule in enabled) append("\n- ${rule.name}: ${rule.description.ifBlank { "（无摘要）" }}")
            append("\n任务匹配时，先用 `loadRule` 取对应规则正文再遵循。")
        }
    }

    /** 仅渲染当轮动态命中的规则正文（挂入当轮末尾 user 消息前缀，不污染 system 前缀缓存）。 */
    fun renderMatchedBodies(rules: List<RuleEntry>, text: String): String? {
        val enabled = rules.filter { it.enabled }
        if (enabled.isEmpty()) return null
        val names = matches(text)
        val loaded = enabled.filter { !it.userDefined && it.name.lowercase() in names && it.content.isNotBlank() }
        if (loaded.isEmpty()) return null
        return buildString {
            append(LOADED_HEADER)
            for ((body, entries) in loaded.groupBy { it.content }) {
                append("\n\n[规则: ").append(entries.joinToString(", ") { it.name }).append("]\n")
                append(body).append("\n[/规则]")
            }
        }
    }

    fun render(rules: List<RuleEntry>, text: String): String? {
        val enabled = rules.filter { it.enabled }
        if (enabled.isEmpty()) return null
        val matched = renderMatchedBodies(enabled, text)
        return buildString {
            append("按需规则 (rules)（名称: 何时使用）：")
            for (rule in enabled) append("\n- ${rule.name}: ${rule.description.ifBlank { "（无摘要）" }}")
            if (matched == null) {
                append("\n任务匹配时，先用 `loadRule` 取对应规则正文再遵循。")
            } else {
                append("\n\n").append(matched)
            }
        }
    }
}
