package com.aharou.feature.agent.presentation.component

import android.content.ClipData
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Brand
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.provider.cacheHitRatePercent
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.agent.presentation.MessageRole
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.ChevronRight
import com.aharou.core.ui.ChevronRotationStyle
import com.aharou.core.ui.ExpandableChevronIcon
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Database
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.RotateCcw
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Volume2
import compose.icons.feathericons.VolumeX
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 工具卡片入场时长（ms）与上浮起点：略微下移再淡入到位，只走 draw 层不影响布局。 */
private const val MESSAGE_ENTRY_ANIM_MS = 260
private val MESSAGE_ENTRY_RISE = 10.dp

/** 一轮任务的划分结果：轮起点 + 轮内所有助手消息（1 轮 n 步）+ 轮末那条。 */
private data class AgentTurn(
    val startMillis: Long,
    val assistantMessages: List<AgentUIMessage>,
    val endMessage: AgentUIMessage
)

/**
 * 一轮任务内的 token 合计：轮内**每一步**（每次 LLM 调用）的输入/输出/缓存命中求和。
 * 与 [computeTaskDurations] 同挂在轮末那条助手消息下，见 [computeTurnUsage]。
 */
@Immutable
internal data class TurnUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cachedInputTokens: Long = 0,
    val inconsistentCache: Boolean = false
)

/** 单次遍历合并产出的每轮元信息：耗时、token 合计与操作行归属，避免对 messages 重复拆分。 */
@Immutable
internal data class TurnMessageMetadata(
    val taskDurations: Map<String, Long>,
    val turnUsages: Map<String, TurnUsage>,
    val actionableMessageIds: Set<String>
)

internal fun computeTurnMessageMetadata(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): TurnMessageMetadata {
    val turns = splitTurns(messages, lastTurnFinished)
    val taskDurations = LinkedHashMap<String, Long>(turns.size)
    val turnUsages = LinkedHashMap<String, TurnUsage>(turns.size)
    for (turn in turns) {
        val endId = turn.endMessage.id
        if (turn.endMessage.timestamp > turn.startMillis) {
            taskDurations[endId] = turn.endMessage.timestamp - turn.startMillis
        }
        turnUsages[endId] = turn.usage()
    }

    val (leading, chatTurns) = splitChatTurns(messages)
    val actionableIds = HashSet<String>(chatTurns.size + 2)
    for (msg in leading) {
        if (msg.rendersActionRow()) actionableIds += msg.id
    }
    for (i in chatTurns.indices) {
        val turn = chatTurns[i]
        val isLastTurn = i == chatTurns.lastIndex
        val turnFinished = !isLastTurn || lastTurnFinished
        if (turnFinished) {
            val resultMsg = turn.messages.lastOrNull { it.isResultCandidate() && it.rendersActionRow() }
                ?: turn.messages.lastOrNull { it.rendersActionRow() }
            if (resultMsg != null) actionableIds += resultMsg.id
        }
    }
    return TurnMessageMetadata(taskDurations, turnUsages, actionableIds)
}

/**
 * 把消息按「用户消息 → 下一个用户消息之前」切成轮。
 *
 * 轮末判定：其后第一条消息是用户消息，或它就是列表末条且本轮已结束（[lastTurnFinished]，
 * 由 agent 是否空闲给出）。仍在生成中的末轮不计入——耗时与用量都要等本轮收工才成立。
 *
 * 上下文压缩插入的锚点/摘要落在轮内（压缩发生在请求前），若参与划分会把轮起点算到压缩
 * 时刻上，故先剔除。
 */
private fun splitTurns(messages: List<AgentUIMessage>, lastTurnFinished: Boolean): List<AgentTurn> {
    val turnMessages = messages.filter {
        !it.isCompactionMarker && !it.isContextSummary && !it.isCompactionFailure && !it.isSamplingLoopStop
    }
    if (turnMessages.isEmpty()) return emptyList()
    val turns = mutableListOf<AgentTurn>()
    var turnStart: Long? = null
    var assistants = mutableListOf<AgentUIMessage>()
    turnMessages.forEachIndexed { index, message ->
        when (message.role) {
            MessageRole.USER -> {
                turnStart = message.timestamp
                assistants = mutableListOf()
            }
            MessageRole.ASSISTANT -> {
                val start = turnStart ?: return@forEachIndexed
                assistants += message
                val isTurnEnd = if (index == turnMessages.lastIndex) {
                    lastTurnFinished
                } else {
                    turnMessages[index + 1].role == MessageRole.USER
                }
                if (isTurnEnd) {
                    turns += AgentTurn(start, assistants.toList(), message)
                    assistants = mutableListOf()
                }
            }
            MessageRole.TOOL -> Unit
        }
    }
    return turns
}

/**
 * 每轮任务的总耗时（毫秒）：轮末助手消息落库时刻 − 该轮用户消息发出时刻，即用户按下发送
 * 到本轮 AI 收工的挂钟时间（含工具执行与等待用户授权的时间）。返回「消息 id → 耗时」，
 * 只有轮末的那条助手消息才有条目。
 */
internal fun computeTaskDurations(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, Long> = splitTurns(messages, lastTurnFinished)
    .filter { it.endMessage.timestamp > it.startMillis }
    .associate { it.endMessage.id to (it.endMessage.timestamp - it.startMillis) }

/** 只在轮末展示合计，避免把一次任务拆成多次调用的零散开销。 */
internal fun computeTurnUsage(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, TurnUsage> = splitTurns(messages, lastTurnFinished).associate { turn ->
    turn.endMessage.id to turn.usage()
}

private fun AgentTurn.usage(): TurnUsage {
    var input = 0L
    var output = 0L
    var cached = 0L
    var inconsistent = false
    for (message in assistantMessages) {
        input += message.inputTokens
        output += message.outputTokens
        if (message.cachedInputTokens in 0..message.inputTokens) cached += message.cachedInputTokens
        else inconsistent = true
    }
    return TurnUsage(input, output, cached, inconsistent)
}

/** 任务耗时格式化：不足 1 分钟显示 `12s`，不足 1 小时显示 `2:05`，更长显示 `1:02:05`。 */
internal fun formatTaskDuration(millis: Long): String {
    val totalSeconds = ((millis + 500) / 1000).coerceAtLeast(1)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    val paddedSeconds = seconds.toString().padStart(2, '0')
    return when {
        hours > 0 -> "$hours:${minutes.toString().padStart(2, '0')}:$paddedSeconds"
        minutes > 0 -> "$minutes:$paddedSeconds"
        else -> "${seconds}s"
    }
}

/** 消息未记录渠道是否上报命中数，零值不占位，矛盾值显示未知。 */
internal fun formatCacheHitRate(inputTokens: Long, cachedInputTokens: Long): String? {
    if (cachedInputTokens == 0L && inputTokens >= 0) return null
    val rate = cacheHitRatePercent(inputTokens, cachedInputTokens) ?: return "-"
    return "${rate.roundToInt()}%"
}

@Composable
internal fun AgentMessageItem(
    message: AgentUIMessage,
    /** 是否为整段会话最新的一条消息（只有它挂「复制 / 更多」）。用户消息不受此限：每条都常驻
     *  这一排按钮，随时能复制或回退自己发的话；助手消息只挂最新一条，避免历史回复下面吊满
     *  重复按钮把聊天记录割碎。时间戳与用量、耗时属于信息，不受它控制。 */
    showActions: Boolean = false,
    liveOutput: String? = null,
    markdownCache: MarkdownRenderCache? = null,
    onRewindClick: ((String) -> Unit)? = null,
    onMoreClick: ((AgentUIMessage) -> Unit)? = null,
    onToolToggle: (() -> Unit)? = null,
    /** 工具行展开态的持久化覆盖（null = 尚未手动开关过，按内容类型取默认）；见 [ToolMessageBody]。 */
    toolExpandedOverride: Boolean? = null,
    /** 工具行手动展开/收起时回传新状态，由上层持久化。 */
    onToolExpandedChange: ((Boolean) -> Unit)? = null,
    /** 本 item 内容的外层内边距：工具调用分组展开时由 [AIChatPanel] 传入缩进，用于区分层级。 */
    contentPadding: PaddingValues = PaddingValues(0.dp),
    /** 本轮任务总耗时（ms）：仅轮末助手消息非空，见 [computeTaskDurations]。 */
    taskDurationMs: Long? = null,
    /** 本轮任务的 token 合计（1 轮 n 步求和）：仅轮末助手消息非空，见 [computeTurnUsage]。 */
    turnUsage: TurnUsage? = null,
    /** 新消息入场动画延迟（ms）：null 表示历史消息直接显示；非 null 时首次组合延迟后淡入展开。 */
    entryDelayMs: Long? = null,
    /** 长消息分块渲染：非 null 时正文 MarkdownContent 只渲染该片段。
     *  分块之间气泡无缝衔接（首块带思考、末块带操作行与底部圆角），复制按钮仍复制整条 message.content。 */
    contentSlice: String? = null,
    /** 是否为分块的首块（渲染思考块、顶部圆角）；非分块消息恒为 true。 */
    isChunkHeader: Boolean = true,
    /** 是否渲染本条消息自带的思考块。默认 true；整轮折叠把思考抽出为独立过程项时传 false，避免重复。 */
    reasoningVisible: Boolean = true,
    /** 思考过程耗时（ms）：由上层记录的思考实际耗时。 */
    reasoningDurationMs: Long? = null,
    /** 单次工具耗时（ms）：仅 TOOL 消息非空，本次进程内记录，见 SessionRunRegistry.toolDurations。 */
    toolDurationMs: Long? = null,
    /** 思考块展开态的外部覆盖（宿主持久化，见 [com.aharou.feature.agent.presentation.AIAgentViewModel.reasoningExpansionOverrides]）；null = 用内部状态。 */
    reasoningExpandedOverride: Boolean? = null,
    /** 手动展开/收起思考块时回传新状态，由上层持久化。 */
    onReasoningExpandedChange: ((Boolean) -> Unit)? = null,
    /** 是否为分块的末块（渲染操作行、底部圆角、与下一条列表 item 的间距）；非分块消息恒为 true。 */
    isChunkFooter: Boolean = true,
    /** 是否在正文上方渲染「身份行」（Soul 图标 + 名字）：每轮助手回复的首条为 true。 */
    showSoulHeader: Boolean = false,
    /** 朗读本条回复；null 时不显示朗读按钮（未配置语音合成模型）。 */
    onReadAloud: ((AgentUIMessage) -> Unit)? = null,
    /** 对话模式：双方消息都用语音条呈现，展开后才看文字。 */
    voiceMode: Boolean = false,
    /** 本条的语音条是否正在播放。 */
    isVoicePlaying: Boolean = false,
    /** 点语音条播放/暂停；null 时退化成普通文字气泡。 */
    onVoiceTogglePlay: (() -> Unit)? = null,
    /** 本条是否正在朗读中（按钮变停止图标）。 */
    isReadingAloud: Boolean = false,
    /** 消息变体：本条在当前变体组中的展示位次（0 起）与版本总数；总数 > 1 时气泡下方显示 ‹ n/N ›。 */
    variantPosition: Int = 0,
    variantCount: Int = 1,
    /** 切换到同组的指定位次；null 时不显示切换器。 */
    onVariantSelect: ((Int) -> Unit)? = null,
    /** 删除当前展示的版本；null 时不显示删除入口。 */
    onVariantDelete: (() -> Unit)? = null,
    /** 会话级撤销压缩入口：只有最近一次压缩的摘要卡片会用到它，见 [CompactionRevertAction]。 */
    compactionRevert: CompactionRevertAction? = null,
) {
    if (message.isCompactionMarker) {
        // 压缩内部锚点不再渲染分隔线：摘要卡片已提供压缩反馈，避免与卡片重复。
        return
    }

    if (message.isContextSummary) {
        CompactionSummaryCard(message, markdownCache, compactionRevert)
        return
    }

    if (message.isCompactionFailure) {
        CompactionFailureCard(message)
        return
    }

    if (message.isSamplingLoopStop) {
        SamplingLoopStopBar(message)
        return
    }

    if (message.isBackgroundNotification) {
        BackgroundNotificationBar(message)
        return
    }

    val hasReasoning = message.role == MessageRole.ASSISTANT && !message.reasoning.isNullOrEmpty()
    val hasContent = message.content.hasVisibleContent()
    val hasAttachments = message.attachments.isNotEmpty()
    // 模型直出的图片走附件落库，纯图消息没有正文与思考，同样要展示（不能提前 return）。
    if (message.role == MessageRole.ASSISTANT && !hasContent && !hasReasoning && !hasAttachments) return

    val isUser = message.role == MessageRole.USER
    val compact = LocalChatAppearance.current.compactMessages
    val bubbleInset = if (compact) Spacing.sm else Spacing.md
    val messageGap = if (compact) Spacing.xs else Spacing.sm
    var copied by remember { mutableStateOf(false) }
    val clipboard = LocalClipboard.current
    val copyScope = rememberCoroutineScope()

    // 工具卡片入场：只对本次浏览期间新追加进来的消息播（entryDelayMs 非空），
    // 历史、切页返回、item 回收重挂载都直接显示（谁该入场由 MessageEntryScheduler 定）。
    // 入场只改 alpha 与 translationY（draw 阶段生效），卡片高度从插入那一帧就到位：
    // 用 AnimatedVisibility 的话未入场的卡片完全不占位，每张卡片入场都让列表高度跳一次，
    // 与贴底跟随的 scrollToItem 叠加就是一连串抖动——而那正是这个动画本来要消除的。
    // 现在列表高度只在消息插入时变一次，之后动画全程不碰布局。
    var entered by rememberSaveable(message.id) { mutableStateOf(entryDelayMs == null) }
    LaunchedEffect(message.id) {
        if (entered) return@LaunchedEffect
        val delayMs = entryDelayMs ?: return@LaunchedEffect
        if (delayMs > 0) delay(delayMs)
        entered = true
    }
    val entryProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = MESSAGE_ENTRY_ANIM_MS, easing = LinearOutSlowInEasing),
        label = "tool-entry"
    )

    // 超长助手消息由 AIChatPanel 拆成多条有界 item（拆块）渲染，这里不再做任何限高内滚；
    // 每条分块都视为普通消息的一段：正文按块渲染、思考只在首块、操作行只在末块。
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 分组成员的层级缩进（见 contentPadding 注释）：加在最外层，卡片自带的分隔细线与
            // 「指令 / 结果」面板都跟着内缩，不会出现分组头与成员行起始位置齐平的观感。
            .padding(contentPadding)
            // LazyColumn 不再统一 spacedBy：末块（或非分块消息）自带与下一条 item 的间距，
            // 相邻分块之间零间距无缝衔接，整段长回复在外观上仍是连续的一整段。
            // 扁平文档流下正文之间没有气泡边框兜底，紧凑排布分清「轮次」。
            .padding(bottom = if (isChunkFooter) messageGap else 0.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        if (showSoulHeader && isChunkHeader && message.role == MessageRole.ASSISTANT) {
            // 每轮助手回复的首条渲染身份行（图标 + 名字，跟 SOUL.md 实时联动）
            SoulChatHeaderRow()
        }
        if (showSoulHeader && isChunkHeader && message.role == MessageRole.USER) {
            // 用户消息首条也带身份行，与助手那条对称（头像 + 名字，读本地用户身份）
            UserChatHeaderRow()
        }
        if (hasReasoning && isChunkHeader && reasoningVisible) {
            // 思考默认收起：折叠行只占一行（显示思考的第一行），要看全文手动点开
            ReasoningBubble(
                text = message.reasoning.orEmpty(),
                cache = markdownCache,
                durationMs = reasoningDurationMs,
                expandedOverride = reasoningExpandedOverride,
                onExpandedChange = onReasoningExpandedChange
            )
        }
        if (hasContent || hasAttachments || message.role != MessageRole.ASSISTANT) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                // 助手消息左对齐，用户消息右对齐
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
            ) {
                if (voiceMode && message.role != MessageRole.TOOL && hasContent && onVoiceTogglePlay != null) {
                    // 对话模式：语音条常驻，展开区在条下方追加文字，条本身不换成文字。
                    var voiceExpanded by rememberSaveable(message.id) { mutableStateOf(false) }
                    VoiceBubble(
                        text = message.content,
                        isUser = isUser,
                        isPlaying = isVoicePlaying,
                        expanded = voiceExpanded,
                        onTogglePlay = onVoiceTogglePlay,
                        onToggleExpand = { voiceExpanded = !voiceExpanded },
                    ) {
                        SelectableMessageContainer {
                            InlineChatContent(
                                text = contentSlice ?: message.content,
                                color = if (isUser) chatUserBubbleTextColor() else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.fillMaxWidth(),
                                cache = markdownCache,
                            )
                        }
                    }
                } else if (hasContent || message.role == MessageRole.TOOL) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (message.role == MessageRole.TOOL) {
                            // 工具行自带 1px 细线与状态图标；这里只负责入场动画（只改 draw 层，不动布局）
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = entryProgress
                                        translationY = (1f - entryProgress) * MESSAGE_ENTRY_RISE.toPx()
                                    }
                            ) {
                                ToolMessageBody(
                                    message = message,
                                    liveOutput = liveOutput,
                                    durationMs = toolDurationMs,
                                    expandedOverride = toolExpandedOverride,
                                    onExpandedChange = onToolExpandedChange,
                                    onToggle = onToolToggle
                                )
                            }
                        } else if (isUser) {
                            // 用户消息：右对齐浅色药丸 + 深色文字（不再整块主题色反白）。
                            Surface(
                                shape = RoundedCornerShape(chatBubbleCorner()),
                                color = chatUserBubbleColor()
                            ) {
                                SelectableMessageContainer {
                                    CompositionLocalProvider(
                                        LocalTextSelectionColors provides TextSelectionColors(
                                            handleColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                            backgroundColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.24f),
                                        )
                                    ) {
                                        // 用户消息不走 Markdown 渲染，这里只把纯文本里的 http(s) 链接
                                        // 注解成可点链接，换行与其它字符原样保留。点击经 LocalUriHandler 派发。
                                        val linkColor = MaterialTheme.colorScheme.primary
                                        val userText = remember(message.content, linkColor) {
                                            linkifyUserText(message.content, linkColor)
                                        }
                                        Text(
                                            text = userText,
                                            color = chatUserBubbleTextColor(),
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(horizontal = bubbleInset, vertical = messageGap)
                                        )
                                    }
                                }
                            }
                        } else if (chatAssistantBubbleEnabled()) {
                            // 分片是同一个气泡，只有真正的首尾需要圆角和上下留白。
                            val corner = chatBubbleCorner()
                            val top = if (isChunkHeader) corner else 0.dp
                            val bottom = if (isChunkFooter) corner else 0.dp
                            Surface(
                                shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
                                color = chatAssistantBubbleColor(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                SelectableMessageContainer {
                                    CompositionLocalProvider(
                                        LocalTextSelectionColors provides TextSelectionColors(
                                            handleColor = MaterialTheme.colorScheme.primary,
                                            backgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.32f),
                                        )
                                    ) {
                                        InlineChatContent(
                                            text = contentSlice ?: message.content,
                                            color = chatAssistantBubbleTextColor(),
                                            modifier = Modifier.padding(
                                                start = bubbleInset, end = bubbleInset,
                                                top = if (isChunkHeader) messageGap else 0.dp,
                                                bottom = if (isChunkFooter) messageGap else 0.dp
                                            ),
                                            cache = markdownCache,
                                        )
                                    }
                                }
                            }
                        } else {
                            // 助手正文：不套容器，直接铺在页面底色上（文档流）。分块之间只留一个段落间距，
                            // 整条消息看起来仍是连续的一段正文。
                            SelectableMessageContainer {
                                CompositionLocalProvider(
                                    LocalTextSelectionColors provides TextSelectionColors(
                                        handleColor = MaterialTheme.colorScheme.primary,
                                        backgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.32f),
                                    )
                                ) {
                                    InlineChatContent(
                                        text = contentSlice ?: message.content,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.fillMaxWidth(),
                                        cache = markdownCache,
                                    )
                                }
                            }
                        }
                    }
                }
                if (isChunkFooter && (isUser || message.role == MessageRole.ASSISTANT) && hasAttachments) {
                    MessageAttachmentList(attachments = message.attachments)
                }
                // 气泡下方的元信息行（工具消息不显示）：用户消息每条都常驻「时间 + 复制/回退/更多」，
                // 助手消息只挂整段会话最新的一条，避免每条回复下面都吊一排按钮把聊天记录割碎。
                // 排列固定为「统计（用量/缓存/耗时）→ 复制 → 更多选项」：信息在前，操作入口收在行尾。
                //
                // 用量与耗时按**本轮合计**（1 轮 n 步的所有调用求和）挂在轮末那条助手消息上：
                // 逐步显示会把一次任务的开销拆成碎片，中间步骤的数字对用户也没有意义。
                val tokenStats = turnUsage
                    ?.takeIf { it.inputTokens > 0 || it.outputTokens > 0 }
                    ?.let {
                        val inStr = formatTokenCount(it.inputTokens)
                        val outStr = formatTokenCount(it.outputTokens)
                        "↑$inStr ↓$outStr"
                    }
                val cacheHitRate = turnUsage?.let {
                    if (it.inconsistentCache) "-" else formatCacheHitRate(it.inputTokens, it.cachedInputTokens)
                }
                val durationText = taskDurationMs?.let { formatTaskDuration(it) }
                val hasMeta = isUser || tokenStats != null || cacheHitRate != null || durationText != null
                val actionsVisible = isUser || showActions
                if ((hasContent || hasAttachments) && message.role != MessageRole.TOOL && isChunkFooter &&
                    (actionsVisible || hasMeta)
                ) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState(), reverseScrolling = true),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val iconTint = MaterialTheme.colorScheme.onSurfaceVariant
                        // 排过内容才补间隔，否则本行首个元素会被凭空缩进一格
                        var emitted = false
                        // 用户消息：时间戳排在复制按钮之前（对齐参考图里气泡下方的「17:55 ⧉」）
                        if (isUser) {
                            ChatMetaText(text = formatClockTime(message.timestamp))
                            emitted = true
                        }
                        val copyButton: @Composable () -> Unit = {
                            MessageActionIconButton(
                                icon = if (copied) FeatherIcons.Check else FeatherIcons.Copy,
                                contentDescription = if (copied) stringResource(R.string.chat_copied) else stringResource(R.string.chat_copy),
                                tint = iconTint,
                                onClick = {
                                    copyScope.launch {
                                        clipboard.setClipEntry(
                                            ClipEntry(ClipData.newPlainText("message", message.content))
                                        )
                                        copied = true
                                    }
                                }
                            )
                        }
                        // 用户消息：复制紧跟时间戳，回退按钮在其后（保持原顺序）
                        if (isUser && actionsVisible) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            if (hasContent) copyButton()
                            if (onRewindClick != null) {
                                MessageActionIconButton(
                                    icon = FeatherIcons.RotateCcw,
                                    contentDescription = stringResource(R.string.checkpoint_rewind_title),
                                    tint = iconTint,
                                    onClick = { onRewindClick(message.id) }
                                )
                            }
                            emitted = true
                        }
                        if (tokenStats != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            ChatMetaText(text = tokenStats)
                            emitted = true
                        }
                        if (cacheHitRate != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Database,
                                contentDescription = stringResource(R.string.chat_cache_hit_rate, cacheHitRate),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = cacheHitRate)
                            emitted = true
                        }
                        if (durationText != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Clock,
                                contentDescription = stringResource(R.string.chat_task_duration, durationText),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = durationText)
                            emitted = true
                        }
                        // 助手消息的复制按钮排在「更多选项」左边（统计信息之后）
                        if (!isUser && actionsVisible && hasContent) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            copyButton()
                            emitted = true
                        }
                        // 朗读紧跟在复制后面：两者都是对这条回复的整体操作
                        // 对话模式下语音条自带播放键，这一排不再重复给朗读入口
                        if (!isUser && !voiceMode && actionsVisible && hasContent && onReadAloud != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            MessageActionIconButton(
                                icon = if (isReadingAloud) FeatherIcons.VolumeX else FeatherIcons.Volume2,
                                contentDescription = stringResource(
                                    if (isReadingAloud) R.string.voice_stop_read_aloud else R.string.voice_read_aloud
                                ),
                                tint = if (isReadingAloud) MaterialTheme.colorScheme.primary else iconTint,
                                onClick = { onReadAloud(message) }
                            )
                            emitted = true
                        }
                        // 「更多选项」排在这一行的**最后**：助手消息里它跟在复制按钮后面（先给信息，
                        // 再给操作入口）；用户消息没有统计项，它自然接着回退按钮，间距与按钮组一致。
                        if (actionsVisible && onMoreClick != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            MessageActionIconButton(
                                icon = FeatherIcons.MoreHorizontal,
                                contentDescription = stringResource(R.string.chat_more_options),
                                tint = iconTint,
                                onClick = { onMoreClick(message) }
                            )
                        }
                    }
                    // 复制成功 1.5s 后恢复图标
                    if (copied) {
                        LaunchedEffect(copied) {
                            delay(1500)
                            copied = false
                        }
                    }
                }
                // 变体切换器：重新生成后的多个回答在气泡下方左右切换，与操作行同处一个右/左对齐列
                if (isChunkFooter && variantCount > 1 && onVariantSelect != null) {
                    MessageVariantSwitcher(
                        position = variantPosition,
                        count = variantCount,
                        onSelect = onVariantSelect,
                        onDelete = onVariantDelete
                    )
                }
            }
        }
    }
}

/**
 * 变体切换器：「‹ n/N ›」+ 删除当前版本，只在该组有多个版本时渲染。
 * 样式对齐消息操作行的小图标按钮，信息用小号弱化字。
 */
@Composable
private fun MessageVariantSwitcher(
    position: Int,
    count: Int,
    onSelect: (Int) -> Unit,
    onDelete: (() -> Unit)?
) {
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        MessageActionIconButton(
            icon = FeatherIcons.ChevronLeft,
            contentDescription = stringResource(R.string.chat_variant_previous),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            enabled = position > 0,
            onClick = { onSelect(position - 1) }
        )
        ChatMetaText(text = stringResource(R.string.chat_variant_counter, position + 1, count))
        MessageActionIconButton(
            icon = FeatherIcons.ChevronRight,
            contentDescription = stringResource(R.string.chat_variant_next),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            enabled = position < count - 1,
            onClick = { onSelect(position + 1) }
        )
        if (onDelete != null) {
            MessageActionIconButton(
                icon = FeatherIcons.Trash2,
                contentDescription = stringResource(R.string.chat_variant_delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun MessageActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(24.dp),
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint),
    ) {
        Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(14.dp))
    }
}

/**
 * 后台任务完成通知的轻量提示条：不作为普通用户气泡展示，仅以紧凑横条形式告知用户
 * 哪个后台命令结束了、成功与否。从通知文本里提取 <status>/<summary> 字段。
 *
 * 正则提到文件级常量：先在 composable 内构造会在每次重组时重新编译图案，
 * 长会话里后台通知频繁出现时会明显拖慢主线程。
 */
private val BG_STATUS_REGEX = Regex("<status>(.*?)</status>")
private val BG_SUMMARY_REGEX = Regex("<summary>(.*?)</summary>")

@Composable
private fun BackgroundNotificationBar(message: AgentUIMessage) {
    val content = message.content
    val (statuses, summaries) = remember(message.id, content) {
        val parsedStatuses = BG_STATUS_REGEX
            .findAll(content).mapNotNull { it.groupValues.getOrNull(1)?.trim()?.lowercase() }.toList()
        val parsedSummaries = BG_SUMMARY_REGEX
            .findAll(content).mapNotNull { it.groupValues.getOrNull(1)?.trim() }.toList()
        parsedStatuses to parsedSummaries
    }
    val dotColor = when {
        // status 为 message 的是代理间消息（非失败），用主色；其余非 completed 视为失败。
        statuses.any { it != "completed" && it != "message" } -> MaterialTheme.colorScheme.error
        statuses.any { it == "message" } -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.semanticColors.success
    }
    val label = when {
        summaries.size <= 1 -> summaries.firstOrNull() ?: stringResource(R.string.chat_bg_command_done)
        else -> {
            // 摘要原文由 domain 层生成（同一份还要喂给 AI），这里不按中文标记切字符串取任务名——
            // 换文案或切到英文界面这段解析就废了。多条时只报数量与失败数。
            val failedCount = statuses.count { it != "completed" }
            if (failedCount > 0) {
                stringResource(R.string.chat_bg_commands_partial_failed, summaries.size, failedCount)
            } else {
                stringResource(R.string.chat_bg_commands_done, summaries.size)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ChatStyle.toolRowMinHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 上下文压缩成功行：默认折叠为「圆点 + 上下文已压缩 + 箭头」，点击展开查看摘要全文。
 * 扁平行 + 弱底面板，与工具行同构，只用圆点颜色区分事件类型。
 */
@Composable
private fun CompactionSummaryCard(
    message: AgentUIMessage,
    markdownCache: MarkdownRenderCache?,
    compactionRevert: CompactionRevertAction?
) {
    // 默认展开：摘要折叠成一行时与工具行同形，很容易被当成普通工具行划过去，
    // 用户反而会以为压缩没生效；展开后是「分隔线 + 摘要正文」，一眼能看见。
    var expanded by remember(message.id) { mutableStateOf(true) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.chat_context_compressed),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && message.content.hasVisibleContent()) {
                Spacer(Modifier.height(Spacing.xs))
                MarkdownContent(
                    text = message.content,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    cache = markdownCache
                )
            }
            // 压缩本身不可见（marker 消息不渲染），撤销入口只能挂在摘要上：按操作记录里的摘要 id 认这一条。
            if (compactionRevert != null && compactionRevert.revertibleSummaryId == message.id) {
                CompactionRevertRow(onClick = compactionRevert.onRevert)
            }
        }
    }
}

/**
 * 采样循环中止提示：模型反复输出同一段内容，回复被截断在半截。一行浅色提示把原因说清楚，
 * 与压缩失败行同构、但无需展开。
 */
@Composable
private fun SamplingLoopStopBar(message: AgentUIMessage) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = message.content.ifBlank { stringResource(R.string.chat_sampling_loop_stopped) },
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

/**
 * 上下文压缩失败行：默认折叠为「圆点 + 压缩失败 + 原因首行 + 箭头」，点击展开查看完整原因。
 * 与工具行同构的扁平行，用 error 色圆点区分。
 */
@Composable
private fun CompactionFailureCard(message: AgentUIMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    val reason = message.content.ifBlank { stringResource(R.string.chat_compaction_failed) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = stringResource(R.string.chat_compaction_failed),
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium
                )
                if (!expanded) {
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = reason.replace("\n", " ").trim(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) stringResource(R.string.common_collapse_action) else stringResource(R.string.common_expand),
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && reason.isNotBlank()) {
                Spacer(Modifier.height(Spacing.xs))
                ChatMonoPanel {
                    Text(
                        text = reason,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }
    }
}

/** 用户消息里的 http(s) 链接；`\S+` 先贪到空白，尾部标点再剥掉。 */
private val USER_MESSAGE_URL = Regex("""https?://\S+""")

/** URL 尾部常被当句读的标点/括号，属于正文而非链接。 */
private const val URL_TRAILING_PUNCT = ".,;:!?)]}>\"'，。；：！？）】》」』、"

/**
 * 把纯文本里的 URL 注解成可点链接，其余内容原样保留（含换行）。用户消息不走 Markdown
 * 渲染，这里只做链接识别，不引入 Markdown 语法副作用；点击由 [LinkAnnotation.Url] 默认
 * 经 LocalUriHandler 派发。
 */
private fun linkifyUserText(text: String, linkColor: Color): AnnotatedString =
    buildAnnotatedString {
        var index = 0
        for (match in USER_MESSAGE_URL.findAll(text)) {
            val url = match.value.trimEnd { it in URL_TRAILING_PUNCT }
            if (url.isEmpty()) continue
            val start = match.range.first
            if (start > index) append(text.substring(index, start))
            withLink(
                LinkAnnotation.Url(
                    url = url,
                    styles = TextLinkStyles(
                        style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                    )
                )
            ) { append(url) }
            index = start + url.length
        }
        if (index < text.length) append(text.substring(index))
    }
