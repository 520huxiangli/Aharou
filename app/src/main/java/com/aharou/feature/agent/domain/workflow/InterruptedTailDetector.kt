package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage

/**
 * 会话尾部「这一轮是不是跑到一半就断了」的形状。
 *
 * 只回答「尾部长什么样」，不回答「现在能不能继续」：是否正在流式、有没有活动会话由调用方另行判断
 * （把两件事混在一起，等待用户回答的轮次也会被误判成可继续）。
 */
enum class InterruptedTailShape {
    /** 工具结果已经补齐（含重启补的占位），但后续那次模型调用没发生。 */
    TOOL_RESULT_TAIL,

    /** 模型要求了工具，但没有任何结果——调用从未执行。 */
    ASSISTANT_TOOL_USE,

    /** 上次停止时写入的「继续」提醒还在尾部，但循环没有重新进入。 */
    CONTINUE_REMINDER,

    /** 用户最后一条之后完全没有回复。 */
    UNANSWERED_USER_TURN,

    /** 正常结束（或尾部不可判定、无可回答内容）。 */
    NONE,
}

/**
 * 中断尾部检测（纯函数，无 IO、无状态）。
 *
 * 接入方式（本轮不写 UI，只约定契约）：
 * 1. 会话被打开、且已判定「不在流式中、没有活动会话」之后，把 `buildHistory` 得到的消息列表交给
 *    [classify]；
 * 2. 返回值不是 [InterruptedTailShape.NONE] 时，在聊天页尾部展示「继续」入口；[UNANSWERED_USER_TURN]
 *    可以直接沿用「重发最后一条用户消息」，其余三种都走 [continueReminderText]；
 * 3. [awaitsUserAnswer] 为 true 时不要展示入口——提问卡片本身就是等在等用户。
 *
 * 与「待回答提问」的边界：尾部 assistant 里的 `askUserQuestion` 调用还没有结果时，问题卡片本身就是
 * 入口，再给「继续」会重复提问——[classify] 对这种尾部返回 [InterruptedTailShape.NONE]。
 */
object InterruptedTailDetector {

    /** 提问工具名：它的调用在没结果时代表「还在等用户回答」，不是中断。 */
    private const val ASK_USER_QUESTION_TOOL = "askUserQuestion"

    /**
     * 停止后「继续」时写入的合成提醒文案标记。
     *
     * 模型面向文本（英文），不是界面文案；[continueReminderText] 产出的正文以它开头。
     */
    const val CONTINUE_REMINDER_MARKER = "The user stopped the previous response"

    /** 供接入方写入「继续」提醒，保证写进去的文本能被 [classify] 认出来。 */
    fun continueReminderText(): String =
        "$CONTINUE_REMINDER_MARKER. Continue from where you left off: take the next tool call, " +
            "or give the user a final answer. Do not repeat work that already finished."

    /** 尾部是否还有一个没被回答的 `askUserQuestion` 调用。这类尾部不算中断。 */
    fun awaitsUserAnswer(messages: List<AgentMessage>): Boolean {
        val ownerIndex = messages.indexOfLast { it is AgentMessage.AssistantMessage && it.toolCalls.isNotEmpty() }
        if (ownerIndex < 0) return false
        return hasUnansweredQuestion(messages, ownerIndex)
    }

    /**
     * 对 [messages] 的尾部分类。空列表、纯文本 assistant 结尾、空用户消息都返回 [InterruptedTailShape.NONE]。
     *
     * 调用方必须先确认「当前没有流式、没有活动会话」，本函数刻意不知道存活状态。
     */
    fun classify(messages: List<AgentMessage>): InterruptedTailShape {
        if (messages.isEmpty()) return InterruptedTailShape.NONE
        return when (val last = messages.last()) {
            is AgentMessage.UserMessage -> classifyUser(last)
            is AgentMessage.AssistantMessage -> classifyAssistant(messages, messages.size - 1)
            is AgentMessage.ToolResultMessage -> classifyToolResultTail(messages)
        }
    }

    /** 尾部是不是任意一种「跑到一半断了」的形状。 */
    fun isInterrupted(messages: List<AgentMessage>): Boolean =
        classify(messages) != InterruptedTailShape.NONE

    private fun classifyUser(last: AgentMessage.UserMessage): InterruptedTailShape {
        val isContinueReminder = last.images.isEmpty() &&
            last.content.trim().startsWith(CONTINUE_REMINDER_MARKER)
        if (isContinueReminder) return InterruptedTailShape.CONTINUE_REMINDER
        // 空用户消息没有可回答的内容，重发还会被服务端拒绝（图片轮单独算有内容）。
        if (last.content.isBlank() && last.images.isEmpty()) return InterruptedTailShape.NONE
        return InterruptedTailShape.UNANSWERED_USER_TURN
    }

    private fun classifyAssistant(messages: List<AgentMessage>, ownerIndex: Int): InterruptedTailShape {
        val owner = messages[ownerIndex] as AgentMessage.AssistantMessage
        if (owner.toolCalls.isEmpty()) return InterruptedTailShape.NONE
        // 提问还在等回答：不是中断，别再问一次。
        if (hasUnansweredQuestion(messages, ownerIndex)) return InterruptedTailShape.NONE
        return InterruptedTailShape.ASSISTANT_TOOL_USE
    }

    private fun classifyToolResultTail(messages: List<AgentMessage>): InterruptedTailShape {
        val ownerIndex = messages.indexOfLast { it is AgentMessage.AssistantMessage && it.toolCalls.isNotEmpty() }
        if (ownerIndex < 0) return InterruptedTailShape.NONE
        if (hasUnansweredQuestion(messages, ownerIndex)) return InterruptedTailShape.NONE
        // 工具结果补齐后模型调用没发生 —— 正是可继续的形状，不论结果是真实执行还是重启补的占位。
        return InterruptedTailShape.TOOL_RESULT_TAIL
    }

    /** [ownerIndex] 这条 assistant 的提问调用里，是否还有没拿到结果的。 */
    private fun hasUnansweredQuestion(messages: List<AgentMessage>, ownerIndex: Int): Boolean {
        val owner = messages[ownerIndex] as? AgentMessage.AssistantMessage ?: return false
        if (owner.toolCalls.none { it.name == ASK_USER_QUESTION_TOOL }) return false
        val answered = answeredCallIds(messages, ownerIndex)
        return owner.toolCalls.any { it.name == ASK_USER_QUESTION_TOOL && it.id !in answered }
    }

    /** [ownerIndex] 这条 assistant 之后、下一条 assistant 之前已经出现过结果的调用 id。 */
    private fun answeredCallIds(messages: List<AgentMessage>, ownerIndex: Int): Set<String> {
        val ids = HashSet<String>()
        for (index in ownerIndex + 1 until messages.size) {
            when (val message = messages[index]) {
                is AgentMessage.ToolResultMessage -> ids.add(message.id)
                is AgentMessage.AssistantMessage -> return ids
                is AgentMessage.UserMessage -> return ids
            }
        }
        return ids
    }
}
