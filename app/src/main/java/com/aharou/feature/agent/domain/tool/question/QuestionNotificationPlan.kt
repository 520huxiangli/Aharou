package com.aharou.feature.agent.domain.tool.question

/**
 * 用户不在前台时，把待答问题翻译成「通知该长什么样」的计划。
 *
 * 纯 Kotlin：不认识 NotificationCompat / NotificationManager / Context，也不读写数据库，
 * 因此可以直接在 JVM 单测里跑。真正发通知、挂 PendingIntent 在 presentation/notification。
 *
 * 布局取舍（参考 openminis 的 UserAskNotificationPlan）：
 * - 一条通知最多三个动作，文字回复本身也占一个动作；
 * - 选项与文字回复放不下时先砍文字回复，绝不只挑前几个选项——少几个选项就是在替用户收窄答案；
 * - 连选项也放不下（多选、选项过多）就只留「回 App 答」，不为省事发明半个答案。
 */
object QuestionNotificationPlan {

    /** 通知栏一条通知最多挂三个动作（含文字回复这个动作本身）。 */
    const val MAX_ACTIONS = 3

    /** 通知里文字作答的长度上限；与面板自由输入同一口径，超长截断而不是拒收。 */
    const val MAX_REPLY_LENGTH = 1000

    /**
     * 剩余可等待时间低于这个值就不再发通知。
     *
     * 与 [AskUserQuestionManager] 重启恢复的 60 秒门槛同口径：剩余不足一分钟的问题马上过期，
     * 通知刚亮就失效，只会白打扰一次。
     */
    const val MIN_REMAINING_MS = 60_000L

    const val ACTION_CONFIRM_ALLOW = "confirm.allow"
    const val ACTION_CONFIRM_CANCEL = "confirm.cancel"

    /** 文字回复（RemoteInput 的结果）。 */
    const val ACTION_REPLY = "reply"

    /** 点通知回 App 作答；它不是一次作答，[QuestionNotificationResponder] 会明确拒绝。 */
    const val ACTION_OPEN_APP = "open"

    private const val OPTION_PREFIX = "opt:"

    fun optionActionId(index: Int): String = OPTION_PREFIX + index

    /** 从动作 id 取回选项序号；不是选项动作时返回 null。 */
    fun optionIndex(actionId: String): Int? =
        if (actionId.startsWith(OPTION_PREFIX)) {
            actionId.removePrefix(OPTION_PREFIX).toIntOrNull()
        } else {
            null
        }

    /** 通知带哪几类控件。 */
    enum class Layout {
        /** 允许 / 取消：只有两个互斥按钮，不给自由文本（判断已由问题本身给全）。 */
        CONFIRM,

        /** 每题一个按钮，放得下时再加文字回复。 */
        OPTIONS,

        /** 没有选项的开放式问题：只能文字回复。 */
        REPLY_ONLY,

        /** 多选或选项过多：通知只做提示，必须回 App 答。 */
        OPEN_ONLY
    }

    /**
     * 通知上的一个按钮。
     *
     * @param actionId 回传时用的动作 id，[QuestionNotificationResponder] 只认这些 id。
     * @param label 按钮文案：直接取选项自己的 label，不做二次改写（改写的释义由模型控制，不经手）。
     * @param description 选项说明，供通知的大文本区展示利弊。
     * @param optionIndex 选项动作对应的选项序号；确认类与文字回复为 null。
     */
    data class NotificationButton(
        val actionId: String,
        val label: String,
        val description: String = "",
        val optionIndex: Int? = null
    )

    /**
     * 一条待发通知的完整描述。
     *
     * @param notificationTag 按「请求 id + 问题序号」唯一；下一题永远是另一条通知，不复用已答那条。
     * @param progressLabel 多问题时的「2/3」，单问题为 null。
     * @param contentText 已带进度前缀的正文。
     * @param buttons 至多 [MAX_ACTIONS] 个按钮，顺序即展示顺序。
     * @param textReply 是否挂文字回复。
     * @param alertWithSound 是否带提示音：只有整次提问的第一题响，逐题推进时保持安静。
     */
    data class Content(
        val requestId: String,
        val questionIndex: Int,
        val questionCount: Int,
        val notificationTag: String,
        val layout: Layout,
        val progressLabel: String?,
        val questionText: String,
        val contentText: String,
        val buttons: List<NotificationButton>,
        val textReply: Boolean,
        val alertWithSound: Boolean
    ) {
        /** 只能回 App：通知该挂一个「开 App」的动作，且不接受任何作答动作。 */
        val opensInAppOnly: Boolean get() = layout == Layout.OPEN_ONLY
    }

    /** 通知撤掉的缘由，供调用方记日志 / 决定是否需要先更新再撤。 */
    enum class DismissReason {
        /** 这一题已经答掉了。 */
        ANSWERED,

        /** 问题过期（30 分钟等不到人）。 */
        EXPIRED,

        /** 被别处答掉了（用户在面板里答完、被新的提问顶替）。 */
        RESOLVED_ELSEWHERE,

        /** 进程重启后恢复失败等其它作废情形。 */
        CANCELLED
    }

    /**
     * 「这条通知该撤了」。
     *
     * @param afterTextReply 作答来自文字回复：Android 15 起系统会为该条通知保留 extended lifetime，
     *   直接 cancel 可能不生效，调用方必须先更新它再撤。
     */
    data class Dismissal(
        val tag: String,
        val requestId: String,
        val reason: DismissReason,
        val afterTextReply: Boolean = false
    )

    /**
     * 按「请求 id + 问题序号」唯一的通知 tag。
     *
     * 不复用：用户答完第 1 题后第 2 题是一条新通知，旧 tag 在被撤掉前也不会被新内容覆盖——
     * 否则通知栏里「已答的题」会被悄悄替换成下一题，用户看到的答案与问题对不上。
     */
    fun tag(requestId: String, index: Int): String = "aharou-question-$requestId-q$index"

    /** 这次提问可能用到的全部 tag；问题数为 0 时也给一个，便于兜底清理。 */
    fun allTags(requestId: String, questionCount: Int): List<String> =
        (0 until maxOf(questionCount, 1)).map { tag(requestId, it) }

    /**
     * 该通知「第一个未答」的问题：多问题时逐题推进，已答的题不再提示。
     *
     * @param answeredIndices 已经在通知里答掉的题号。
     */
    fun firstOpenIndex(questions: List<QuestionItem>, answeredIndices: Set<Int>): Int? =
        questions.indices.firstOrNull { it !in answeredIndices }

    /**
     * 生成当前该展示的那条通知；全部答完时返回 null。
     *
     * @param answeredIndices 已在通知里答掉的题号（多问题时只通知第一个未答）。
     */
    fun content(
        requestId: String,
        questions: List<QuestionItem>,
        answeredIndices: Set<Int> = emptySet()
    ): Content? {
        val index = firstOpenIndex(questions, answeredIndices) ?: return null
        val question = questions[index]
        val progress = if (questions.size > 1) "${index + 1}/${questions.size}" else null
        val questionText = question.question.trim()
        val shape = shapeOf(question)
        return Content(
            requestId = requestId,
            questionIndex = index,
            questionCount = questions.size,
            notificationTag = tag(requestId, index),
            layout = shape.layout,
            progressLabel = progress,
            questionText = questionText,
            contentText = if (progress != null) "$progress · $questionText" else questionText,
            buttons = shape.buttons,
            textReply = shape.textReply,
            // 只有整次提问的第一题响：逐题推进时提醒一下就够了，不必每答一题再响一次。
            alertWithSound = answeredIndices.isEmpty()
        )
    }

    /**
     * 现在该不该发通知、发哪条。
     *
     * 同一题只提示一次由调用方去重（记住上次发过的 tag）：计划本身无状态，重复进入这里
     * 仍会返回同一份内容。App 在前台时不发——面板就在眼前，通知只会分走注意力。
     *
     * @param remainingMs 该问题剩余可等待时长，取自 [AskUserQuestionManager.deadlineMs] 与当前时间之差；
     *   null 表示没有待答问题。
     */
    fun postable(
        pending: PendingUserQuestion?,
        answeredIndices: Set<Int>,
        remainingMs: Long?,
        appInForeground: Boolean,
        enabled: Boolean
    ): Content? {
        if (pending == null || !enabled || appInForeground) return null
        if (remainingMs == null || remainingMs < MIN_REMAINING_MS) return null
        return content(pending.id, pending.questions, answeredIndices)
    }

    /** 剩余可等待时长；没有截止时间时返回 null。 */
    fun remainingMs(deadlineMs: Long?, nowMs: Long): Long? =
        deadlineMs?.let { it - nowMs }

    /** 是否已经过了作答截止时间。截止时间未知按过期处理：宁可明说失效，也不让动作落进空等待。 */
    fun hasTimedOut(deadlineMs: Long?, nowMs: Long): Boolean =
        deadlineMs == null || nowMs >= deadlineMs

    /**
     * 需要撤掉的通知清单（只返回数据，不碰 NotificationManager）。
     *
     * @param keepTag 要保留的那条（通常是刚生成的新通知）；null 表示这次提问的通知全部撤掉。
     * @param afterTextReply 本次作答来自文字回复，调用方需先更新再撤。
     */
    fun dismissals(
        requestId: String,
        questionCount: Int,
        reason: DismissReason,
        afterTextReply: Boolean = false,
        keepTag: String? = null
    ): List<Dismissal> =
        allTags(requestId, questionCount)
            .filter { it != keepTag }
            .map { Dismissal(tag = it, requestId = requestId, reason = reason, afterTextReply = afterTextReply) }

    // ── 布局判定 ──────────────────────────────────────────────────────────

    private data class Shape(
        val layout: Layout,
        val buttons: List<NotificationButton>,
        val textReply: Boolean
    )

    private fun shapeOf(question: QuestionItem): Shape {
        val confirm = confirmPair(question)
        if (confirm != null) {
            val (allowIndex, cancelIndex) = confirm
            // 左否定右肯定，与工具授权通知同一顺序：误点最先落在「取消」上。
            return Shape(
                layout = Layout.CONFIRM,
                buttons = listOf(
                    buttonFor(question, cancelIndex, ACTION_CONFIRM_CANCEL),
                    buttonFor(question, allowIndex, ACTION_CONFIRM_ALLOW)
                ),
                textReply = false
            )
        }
        val options = question.options
        return when {
            // 多选在一条通知里做不了：勾选状态无处保存，只给「回 App 答」。
            question.multiSelect -> Shape(Layout.OPEN_ONLY, emptyList(), false)
            options.isEmpty() -> Shape(Layout.REPLY_ONLY, emptyList(), true)
            options.size + 1 <= MAX_ACTIONS ->
                Shape(Layout.OPTIONS, optionButtons(question), textReply = true)
            options.size <= MAX_ACTIONS ->
                Shape(Layout.OPTIONS, optionButtons(question), textReply = false)
            else -> Shape(Layout.OPEN_ONLY, emptyList(), false)
        }
    }

    private fun optionButtons(question: QuestionItem): List<NotificationButton> =
        question.options.indices
            .take(MAX_ACTIONS)
            .map { index -> buttonFor(question, index, optionActionId(index)) }

    private fun buttonFor(question: QuestionItem, index: Int, actionId: String): NotificationButton {
        val option = question.options[index]
        return NotificationButton(
            actionId = actionId,
            label = option.label,
            description = option.description,
            optionIndex = index
        )
    }

    private val CONFIRM_AFFIRMATIVE = setOf(
        "允许", "同意", "确认", "是", "可以", "继续", "批准", "执行",
        "allow", "approve", "yes", "ok", "okay", "continue", "proceed", "confirm"
    )

    private val CONFIRM_NEGATIVE = setOf(
        "取消", "拒绝", "不同意", "否", "不允许", "不", "停止", "放弃",
        "cancel", "deny", "reject", "no", "abort", "stop"
    )

    /**
     * 识别「是不是一道确认题」：单选、恰好两个选项、且一个肯定一个否定。
     *
     * 领域模型没有独立的确认类型（[QuestionItem] 只有选项），只能从选项文案认；
     * 认错的代价仅是少一个文字回复入口（点通知回面板仍可自由作答），不会改变答案语义——
     * 按钮上用的仍是选项自己的 label，回传的也是该选项。
     *
     * @return (肯定项序号, 否定项序号)；不像确认题时返回 null。
     */
    fun confirmPair(question: QuestionItem): Pair<Int, Int>? {
        if (question.multiSelect) return null
        if (question.options.size != 2) return null
        val labels = question.options.map { normalizeLabel(it.label) }
        val allow = labels.indexOfFirst { it in CONFIRM_AFFIRMATIVE }
        val deny = labels.indexOfFirst { it in CONFIRM_NEGATIVE }
        if (allow < 0 || deny < 0 || allow == deny) return null
        return allow to deny
    }

    private fun normalizeLabel(raw: String): String =
        raw.trim().trim('「', '」', '『', '』', '"', '\'', '“', '”', '（', '）', '(', ')', '。', '，', ',', '.').trim().lowercase()
}
