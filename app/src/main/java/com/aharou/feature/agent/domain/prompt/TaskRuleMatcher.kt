package com.aharou.feature.agent.domain.prompt

import com.aharou.feature.agent.domain.rule.RuleRepository.RuleEntry

internal object TaskRuleMatcher {
    private val triggers = mapOf(
        "code-exploration" to Regex("(?:分析|梳理|理解|熟悉|介绍|看懂).{0,10}(?:项目|仓库|代码库|架构|源码)|(?:追踪|梳理|分析|理清).{0,8}调用链|\\b(?:explore|explain|map) (?:this |the )?(?:codebase|repository|architecture)\\b"),
        "debugging-workflow" to Regex("(?:修复|修好|修一下|排查|定位|解决|调试|分析|看看|查一下|查查).{0,12}(?:闪退|崩溃|报错|异常|故障|死锁|bug|crash|anr)|(?:闪退|崩溃|报错|异常|bug).{0,6}(?:原因|怎么修|怎么解决|修好|修了|还没|还在|复现)|(?:接口|请求|页面|构建|应用).{0,6}(?:报错|失败|超时|异常|404|500|502|503)|(?:为什么|为啥|怎么).{0,6}(?:报错|失败|超时|404|500|502|503|连不上|不生效|没生效|打不开|起不来)|\\b(?:debug|diagnose|fix) (?:this |the |a )?(?:bug|crash|error|failure)\\b"),
        "context-efficiency" to Regex("上下文(?:过长|超限|溢出|爆了)|(?:压缩|优化|精简|管理).{0,6}(?:上下文|长会话)|(?:减少|降低|节省).{0,6}(?:token|重复读取)|\\b(?:reduce token usage|context overflow|compress context)\\b"),
        "multi-agent-coordination" to Regex("(?:派发|派出|分配|调用|启用|使用|安排|让).{0,6}(?:子代理|多个代理|多代理|多智能体)|(?:多代理|子代理|多智能体).{0,6}(?:并行|协作|分工)|并行(?:调研|审查)|\\b(?:delegate to|use|spawn) (?:multiple )?sub-?agents?\\b"),
        "large-task-execution" to Regex("跨模块.{0,6}(?:重构|迁移|改造)|(?:重构|迁移).{0,5}整个项目|分阶段.{0,6}(?:执行|实施|迁移|重构)|拆解.{0,4}(?:大型|复杂)任务|(?:从断点|中断后|压缩后|上次断了).{0,6}(?:继续|恢复|续做)|(?:子代理|任务|会话).{0,6}(?:中断了|意外中断|失败后继续)|(?:接着|继续|从).{0,8}(?:上次|之前|断点|剩下的|没做完的)|(?:把|将).{0,6}(?:剩下的|没做完的|剩余的).{0,6}(?:干完|做完|完成|搞定)|\\b(?:multi-stage migration|cross-module refactor|resume from checkpoint|resume interrupted task)\\b"),
        "code-review" to Regex("代码(?:审查|评审|走查|review)|(?:审查|评审|复核|审一下|看看|检查|评估|review).{0,10}(?:代码|改动|变更|提交|合并请求|pr(?![a-z])|diff|数据.{0,4}丢失|数据一致性|并发|缓存|事务|界面|布局|ui(?![a-z]))|(?:代码|改动|变更|pr(?![a-z])|diff).{0,8}(?:有没有|是否有).{0,4}(?:问题|风险|隐患|漏洞)|(?:并发写入|缓存失效|事务回滚|同步冲突)|(?:界面|布局).{0,5}(?:遮挡|错位|适配)|(?:文档|手册).{0,5}(?:过时|不一致)|(?:同步|更新|对齐).{0,8}(?:使用指南|文档|手册)|\\b(?:code review|ui review|ux review|review (?:this |the )?(?:pr|patch|code|diff|changes|pull request|ui|layout)|sync (?:the )?docs)\\b"),
        "performance-optimization" to Regex("(?:优化|提高|提升|分析|排查|查一下|看看|解决|降低|减少|改善|评估).{0,12}(?:性能|卡顿|流畅|掉帧|延迟|耗时|内存占用|耗电|响应速度)|(?:性能|卡顿|流畅度|帧率|延迟|内存占用|耗电|响应速度).{0,8}(?:优化|瓶颈|分析|问题|影响|下降|退化|变差)|(?:很卡|太卡|好卡|变卡|有点卡|卡顿|卡死|卡住|掉帧|不流畅|变慢|很慢|太慢|启动慢|加载慢)|(?:为什么|为啥|怎么|看看|查一下|排查).{0,6}(?:卡|慢)(?![片通号券])|\\b(?:optimi[sz]e (?:performance|latency)|performance (?:optimization|impact)|reduce latency)\\b"),
        "dependency-management" to Regex("(?:升级|更新|检查|排查|解决|梳理).{0,10}(?:依赖|版本冲突)|依赖(?:冲突|升级|版本不兼容)|\\b(?:(?:update|upgrade|check) dependencies|dependency conflicts?)\\b"),
        "task-completion-audit" to Regex("(?:全部|都|还有哪些|哪里|有没有|是否|是不是).{0,6}(?:做完|没做完|没做|完成了|改完|弄完|写完|遗漏|漏项|未完成)|(?:核对|复核|检查|验收).{0,8}(?:完成情况|任务清单|交付物|剩余项)|\\b(?:completion audit|what is left|is everything done)\\b"),
        "test-verification" to Regex("(?:跑|写|补|检查|核对|验证|排查|执行|运行|修复).{0,8}(?:测试|单测|单元测试|回归测试|测试用例|测试报告|构建结果)|(?:测试|单测|单元测试|回归测试).{0,8}(?:跑|执行|运行|通过|失败|没过|报错|覆盖)|\\b(?:run|write|fix|verify) (?:the )?(?:unit |regression )?tests?\\b"),
        "cross-session-review" to Regex("(?:复核|回查|核实|看看|查看|接手|检查|对照).{0,10}(?:另一个|其他|上个|上一个|之前的|上次的)会话|跨会话(?:复核|核对|接手)|\\b(?:review|check) (?:the )?(?:other|previous) session\\b"),
        "security-and-privacy" to Regex("(?:安全|隐私|权限).{0,6}(?:审查|审计|评估|排查|检查|漏洞|风险|越界|边界|问题|隐患|泄漏)|(?:检查|排查|审查|核实|评估|看看).{0,8}(?:安全|隐私|权限|凭据|密钥|越权|注入|泄漏)|(?:排查|检查|修复|防止).{0,8}(?:安全漏洞|注入|路径穿越|越权|权限绕过|凭据泄漏|密钥泄漏|隐私泄漏)|\\b(?:security (?:audit|review)|privacy review|path traversal|command injection|credential leak)\\b"),
        "git-workflow" to Regex("\\bgit\\b|提交(?:信息|记录|规范|一下|这段|代码|改动)|推送(?:到|远端|代码|分支|一下|上去|仓库)|强推|变基|合并冲突|回滚(?:提交|版本|这次|到)|分支(?:切换|合并|删除)|stash|\\bcommit\\b"),
        "browser-automation" to Regex("浏览器|打开(?:这个|那个|一下)?(?:网页|链接|网址)|网页(?:抓取|自动化|操作|点击|填写)|抓(?:取|一下)?(?:网页|页面)|填写表单|提交表单|爬虫|\\bbrowser\\b")
    )
    private val clauses = Regex("[，。！？；,;!?]+")
    private val quoted = Regex("`[^`]*`|“[^”]*”|「[^」]*」|\"[^\"]*\"")
    private val skip = Regex("(?<!要)不要|(?<!需)不需要|(?<!用)不用|无需|别再|暂不|先别|禁止|不是要|什么是|是什么意思|举例|例如|翻译|改写句子|^\\s*(?:别|不必|不想|不许|不跑|不做)|\\b(?:do not|don't|what is|example)\\b")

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
            append("\n本轮已注入的规则直接遵循；其余匹配项按清单名称用 `loadRule` 补取。")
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
                append("\n本轮已注入的规则直接遵循；其余匹配项按清单名称用 `loadRule` 补取。")
            } else {
                append("\n\n").append(matched)
            }
        }
    }
}
