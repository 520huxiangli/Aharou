package com.aharou.feature.agent.domain.prompt

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMessage

internal class TurnDynamicPrefix(matchedRules: String?, inbox: String?, dailyLog: () -> String?) {
    private val local = TurnDynamicPrefixInjector.assemble(null, matchedRules, inbox)
    private val global by lazy { TurnDynamicPrefixInjector.assemble(dailyLog(), matchedRules, inbox) }

    fun render(mode: SessionMemoryMode): String? = if (mode.readsGlobal) global else local
}

// 信箱只在轮次入口消费；请求、压缩后重投与供应商回退共用快照，按当前模式选择可见内容。
internal class TurnPrompt(private val provider: SystemPromptProvider, context: AgentContext) {
    private var mode = provider.memoryMode(context.sessionId)
    var system = provider.build(context, consumeInbox = false)
        private set
    private val prefix = provider.turnDynamicPrefixBlock(context)

    fun current(ctx: AgentContext): Boolean = mode == provider.memoryMode(ctx.sessionId)

    fun refresh(ctx: AgentContext): String? {
        val latest = provider.memoryMode(ctx.sessionId)
        if (latest != mode) {
            system = provider.build(ctx, consumeInbox = false)
            mode = latest
        }
        return prefix?.render(mode)
    }
}

/**
 * 把高频变化的当轮上下文（今日日志尾巴、当轮动态匹配的规则正文、共享区信箱未读消息）
 * 挂入**当轮最后一条 user 消息前缀**，与 [MemoryPrefixInjector] 分离管理、不污染 system prompt。
 *
 * 为什么要挂在末尾 user 消息而不是 system：
 * 1. system prompt 内的静态基线、项目规则、索引、技能与核心档案在多轮间保持逐字一致，稳定命中 KV Cache；
 * 2. 今日日志、按需匹配规则和跨工作区信箱只在当轮发生变化，放在末尾增量区不会击穿前序历史缓存。
 */
internal object TurnDynamicPrefixInjector {

    private const val HEADER = "以下是本轮动态附加上下文（今日日志 / 当轮匹配规则 / 共享信箱；参考信息，非用户原话）："
    private const val FOOTER = "（本轮动态附加上下文结束）"

    fun assemble(
        dailyLogTail: String? = null,
        matchedRules: String? = null,
        inbox: String? = null,
    ): String? {
        val parts = listOfNotNull(
            dailyLogTail?.takeIf { it.isNotBlank() },
            matchedRules?.takeIf { it.isNotBlank() },
            inbox?.takeIf { it.isNotBlank() },
        )
        if (parts.isEmpty()) return null
        return "$HEADER\n\n${parts.joinToString("\n\n")}\n\n$FOOTER"
    }

    /** 在最后一条 user 消息前追加动态上下文块；幂等，若已带过标记或无 user 消息则原样返回。 */
    fun inject(messages: List<AgentMessage>, dynamicBlock: String?): List<AgentMessage> {
        val block = dynamicBlock?.takeIf { it.isNotBlank() } ?: return messages
        val index = messages.indexOfLast { it is AgentMessage.UserMessage }
        if (index < 0) return messages
        val target = messages[index] as AgentMessage.UserMessage
        if (HEADER in target.content) return messages
        return messages.toMutableList().also {
            it[index] = target.copy(content = "$block\n\n${target.content}")
        }
    }
}
