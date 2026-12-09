package com.aharou.feature.agent.domain.tool.question

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通知作答的领域入口：把「通知动作 id / 文字回复」回填成 [SingleAnswer]，逐题攒齐后交给
 * [AskUserQuestionManager] 唤醒挂起的提问。
 *
 * 为什么需要一份状态：多问题时通知逐题推进（先第 1 题、答完再第 2 题），而
 * [AskUserQuestionManager.resolve] 只接受整份作答。所以这里记住「这次提问已经答了哪几题、答案是什么」，
 * 最后一题到齐时一次性 resolve。状态只在内存里，请求消失（别处答完 / 超时）就跟着丢掉。
 *
 * 失败一律返回 [NotificationAnswerOutcome.Rejected] 加原因，不返回 Boolean、不静默丢弃：
 * 陈旧通知（别处已答、已超时、换了请求）必须让调用方记日志并撤掉那条通知。
 */
@Singleton
class QuestionNotificationResponder @Inject constructor(
    private val manager: AskUserQuestionManager
) {

    private val lock = Any()

    /** requestId -> (题号 -> 该题答案)。只在本次提问活着期间有意义。 */
    private val partial = mutableMapOf<String, MutableMap<Int, SingleAnswer>>()

    /** 已经在通知里答掉的题号；请求已不在等待时自动清空并返回空集。 */
    fun answeredIndices(requestId: String): Set<Int> {
        if (manager.pendingQuestion.value?.id != requestId) {
            forget(requestId)
            return emptySet()
        }
        return synchronized(lock) { partial[requestId]?.keys?.toSet().orEmpty() }
    }

    /**
     * 通知里已经答出的部分答案，与问题同序（未答为 null）；供面板预填，避免用户回到 App 后
     * 看到自己刚刚在通知里选过的题又是空的。
     */
    fun partialAnswers(requestId: String): List<SingleAnswer?> {
        val pending = manager.pendingQuestion.value?.takeIf { it.id == requestId } ?: run {
            forget(requestId)
            return emptyList()
        }
        val answers = synchronized(lock) { partial[requestId]?.toMap().orEmpty() }
        return List(pending.questions.size) { answers[it] }
    }

    /** 丢弃这份提问的零散作答（请求结束、被替换时调用）。 */
    fun forget(requestId: String) {
        synchronized(lock) { partial.remove(requestId) }
    }

    /**
     * 处理一次通知作答。
     *
     * @param requestId 通知携带的请求 id；与当前待答问题不一致即判陈旧。
     * @param questionIndex 通知对应的题号；只接受「第一个未答」的那题。
     * @param actionId 取自 [QuestionNotificationPlan] 的动作 id。
     * @param text 文字回复内容；[QuestionNotificationPlan.ACTION_REPLY] 之外的动作为 null。
     * @param nowMs 判定过期用的当前时间（测试可注入）。
     */
    fun respond(
        requestId: String,
        questionIndex: Int,
        actionId: String,
        text: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): NotificationAnswerOutcome {
        val pending = manager.pendingQuestion.value
        if (pending == null) {
            forget(requestId)
            return NotificationAnswerOutcome.Rejected(NotificationRejection.NO_PENDING_QUESTION)
        }
        if (pending.id != requestId) {
            // 换了请求：旧请求的零散作答留着，等同 id 再次出现就会串味。
            forget(requestId)
            return NotificationAnswerOutcome.Rejected(NotificationRejection.STALE_REQUEST)
        }
        val question = pending.questions.getOrNull(questionIndex)
            ?: return NotificationAnswerOutcome.Rejected(NotificationRejection.NO_SUCH_QUESTION)
        if (QuestionNotificationPlan.hasTimedOut(manager.deadlineMs(), nowMs)) {
            forget(requestId)
            return NotificationAnswerOutcome.Rejected(NotificationRejection.EXPIRED)
        }
        val answered = answeredIndices(requestId)
        val content = QuestionNotificationPlan.content(requestId, pending.questions, answered)
            ?: return NotificationAnswerOutcome.Rejected(NotificationRejection.NO_PENDING_QUESTION)
        if (content.questionIndex != questionIndex) {
            return NotificationAnswerOutcome.Rejected(NotificationRejection.NOT_NEXT_QUESTION)
        }

        val answer = when (actionId) {
            QuestionNotificationPlan.ACTION_CONFIRM_ALLOW,
            QuestionNotificationPlan.ACTION_CONFIRM_CANCEL -> {
                // 确认题只认通知上真挂着的那两个动作：动作与布局对不上就是陈旧通知。
                val button = content.buttons.firstOrNull { it.actionId == actionId }
                    ?: return NotificationAnswerOutcome.Rejected(NotificationRejection.ACTION_NOT_OFFERED)
                SingleAnswer(question = question.question, selected = listOf(button.label))
            }

            QuestionNotificationPlan.ACTION_REPLY -> {
                if (!content.textReply) {
                    return NotificationAnswerOutcome.Rejected(NotificationRejection.ACTION_NOT_OFFERED)
                }
                val trimmed = text?.trim().orEmpty()
                if (trimmed.isEmpty()) {
                    return NotificationAnswerOutcome.Rejected(NotificationRejection.EMPTY_REPLY)
                }
                SingleAnswer(
                    question = question.question,
                    selected = emptyList(),
                    customText = trimmed.take(QuestionNotificationPlan.MAX_REPLY_LENGTH)
                )
            }

            QuestionNotificationPlan.ACTION_OPEN_APP ->
                return NotificationAnswerOutcome.Rejected(NotificationRejection.ACTION_NOT_OFFERED)

            else -> {
                val optionIndex = QuestionNotificationPlan.optionIndex(actionId)
                    ?: return NotificationAnswerOutcome.Rejected(NotificationRejection.UNKNOWN_ACTION)
                val option = question.options.getOrNull(optionIndex)
                val offered = content.buttons.any { it.actionId == actionId }
                if (option == null || !offered) {
                    return NotificationAnswerOutcome.Rejected(NotificationRejection.ACTION_NOT_OFFERED)
                }
                SingleAnswer(question = question.question, selected = listOf(option.label))
            }
        }

        val afterTextReply = actionId == QuestionNotificationPlan.ACTION_REPLY
        val answers = synchronized(lock) {
            val slots = partial.getOrPut(requestId) { mutableMapOf() }
            slots[questionIndex] = answer
            slots.toSortedMap()
        }
        val nextIndex = QuestionNotificationPlan.firstOpenIndex(pending.questions, answers.keys)
        if (nextIndex != null) {
            val next = QuestionNotificationPlan.content(requestId, pending.questions, answers.keys)
                ?: return NotificationAnswerOutcome.Rejected(NotificationRejection.NO_PENDING_QUESTION)
            return NotificationAnswerOutcome.Advanced(
                answeredIndex = questionIndex,
                next = next,
                dismissals = QuestionNotificationPlan.dismissals(
                    requestId = requestId,
                    questionCount = pending.questions.size,
                    reason = QuestionNotificationPlan.DismissReason.ANSWERED,
                    afterTextReply = afterTextReply,
                    keepTag = next.notificationTag
                )
            )
        }

        val ordered = pending.questions.mapIndexed { index, item ->
            answers[index] ?: SingleAnswer(question = item.question, selected = emptyList())
        }
        val resolved = manager.resolve(requestId, UserQuestionAnswer(ordered))
        forget(requestId)
        if (!resolved) {
            // 攒齐的同时被别处答掉 / 等待已结束：manager 已无此请求，不能假装成功。
            return NotificationAnswerOutcome.Rejected(NotificationRejection.RESOLVED_ELSEWHERE)
        }
        return NotificationAnswerOutcome.Completed(
            answeredIndices = answers.keys.toSet(),
            dismissals = QuestionNotificationPlan.dismissals(
                requestId = requestId,
                questionCount = pending.questions.size,
                reason = QuestionNotificationPlan.DismissReason.ANSWERED,
                afterTextReply = afterTextReply
            ),
            afterTextReply = afterTextReply
        )
    }
}

/** 通知作答的处理结果。 */
sealed interface NotificationAnswerOutcome {

    /** 这一题答了，还有下一题：把 [next] 发成新通知，并按 [dismissals] 撤掉旧的。 */
    data class Advanced(
        val answeredIndex: Int,
        val next: QuestionNotificationPlan.Content,
        val dismissals: List<QuestionNotificationPlan.Dismissal>
    ) : NotificationAnswerOutcome

    /** 最后一题答完，整次提问已交给 [AskUserQuestionManager.resolve] 唤醒。 */
    data class Completed(
        val answeredIndices: Set<Int>,
        val dismissals: List<QuestionNotificationPlan.Dismissal>,
        val afterTextReply: Boolean
    ) : NotificationAnswerOutcome

    /** 动作无效 / 过期，什么都没改。 */
    data class Rejected(val reason: NotificationRejection) : NotificationAnswerOutcome
}

/** [NotificationAnswerOutcome.Rejected] 的原因。 */
enum class NotificationRejection {
    /** 当前没有待答问题（已答完、已超时、进程刚重启还没恢复）。 */
    NO_PENDING_QUESTION,

    /** 请求 id 与当前待答问题不符：陈旧通知，或问题已被别处答掉后换了新提问。 */
    STALE_REQUEST,

    /** 题号越界。 */
    NO_SUCH_QUESTION,

    /** 不是「第一个未答」的那题：通知只能逐题推进，跳答会让前面的题空着。 */
    NOT_NEXT_QUESTION,

    /** 已过 30 分钟作答截止时间，答案无处交付。 */
    EXPIRED,

    /** 动作 id 不认识。 */
    UNKNOWN_ACTION,

    /** 动作不属于这道题当前的通知（选项序号不存在、该题不给文字回复、点了「回 App 答」）。 */
    ACTION_NOT_OFFERED,

    /** 文字回复全是空白。 */
    EMPTY_REPLY,

    /** 攒齐时 manager 已无此请求：别处先答掉了。 */
    RESOLVED_ELSEWHERE
}
