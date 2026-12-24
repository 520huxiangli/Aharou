package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.aharou.R
import com.aharou.core.ui.fadeOnChange
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.RunningToolOutput
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.voice.presentation.ReadAloudViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class RunningToolSummary(val messageIds: Set<String>, val activeName: String?)

internal fun runningToolSummary(tools: List<RunningToolOutput>) = RunningToolSummary(
    messageIds = tools.mapTo(HashSet()) { it.messageId },
    activeName = tools.lastOrNull()?.toolName?.takeIf { it.isNotBlank() },
)

@Composable
internal fun rememberRunningToolSummary(viewModel: AIAgentViewModel): RunningToolSummary {
    val tools = viewModel.runningTool
    val summary = remember(tools) { tools.map { runningToolSummary(it) }.distinctUntilChanged() }
    val initial = remember(tools) { runningToolSummary(tools.value) }
    return summary.collectAsStateWithLifecycle(initialValue = initial).value
}

@Composable
internal fun liveToolOutput(viewModel: AIAgentViewModel, messageId: String): String? {
    val tools = viewModel.runningTool
    val output = remember(tools, messageId) {
        tools.map { list -> list.firstOrNull { it.messageId == messageId }?.text }.distinctUntilChanged()
    }
    return output.collectAsStateWithLifecycle(
        initialValue = tools.value.firstOrNull { it.messageId == messageId }?.text,
    ).value
}

@Composable
internal fun ToolComputerSheetHost(viewModel: AIAgentViewModel, messages: List<AgentUIMessage>) {
    val target by ToolComputerSignal.target.collectAsStateWithLifecycle()
    var openId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(target) {
        openId = target ?: return@LaunchedEffect
        ToolComputerSignal.consume()
    }
    val messageId = openId ?: return
    val tools by viewModel.runningTool.collectAsStateWithLifecycle()
    AharouComputerSheet(
        messages = messages,
        initialMessageId = messageId,
        browserPool = viewModel.browserTabPool,
        liveOutputFor = { id -> tools.firstOrNull { it.messageId == id }?.text },
        vdCapture = { viewModel.captureVdFrame(it) },
        onDismiss = { openId = null },
    )
}

internal suspend fun relayReadAloudStream(
    text: Flow<String?>,
    feed: (String) -> Unit,
    finish: () -> Unit,
) {
    text.collect { if (it.isNullOrBlank()) finish() else feed(it) }
}

// 尾部气泡离屏会被回收，朗读必须跟随面板生命周期而不是列表项。
@Composable
internal fun StreamingReadAloudHost(viewModel: AIAgentViewModel, reader: ReadAloudViewModel) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, reader, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            relayReadAloudStream(viewModel.streamingText, reader::feedStream, reader::finishStream)
        }
    }
}

/**
 * 流式尾巴的状态枚举：避免使用 Crossfade（按 targetState 缓存 content 会导致流式文本更新不刷新）。
 */
internal enum class TailKind { THINKING, STREAMING, QUEUED, COMPACTING, RETRYING, KEY_SWITCHED, NONE }

/**
 * 下沉后的流式尾巴宿主：把每 60ms 吐字的高频 StateFlow（`streamingText` / `streamingReasoning` /
 * `preparingToolProgress` / `retryState` 等）隔绝在独立组合作用域内，避免流式期间拖累外层
 * `AIChatPanel` 全量重组。
 */
@Composable
internal fun StreamingTailHost(
    viewModel: AIAgentViewModel,
    activeToolName: String?,
    currentSessionId: String?,
    messages: List<AgentUIMessage>,
    isBusy: Boolean,
    pendingPermissionActive: Boolean,
    pendingQuestionActive: Boolean,
    markdownCache: MarkdownRenderCache,
    reasoningExpandedOverride: Boolean?,
    onReasoningExpandedChange: (Boolean) -> Unit,
    onStreamingContentChanged: () -> Unit,
) {
    val isCompacting by viewModel.isCompacting.collectAsStateWithLifecycle()
    val retryState by viewModel.retryState.collectAsStateWithLifecycle()
    val requestQueueState by viewModel.requestQueueState.collectAsStateWithLifecycle()
    val keySwitchState by viewModel.keySwitchState.collectAsStateWithLifecycle()
    val streamingText by viewModel.streamingText.collectAsStateWithLifecycle()
    val streamingReasoning by viewModel.streamingReasoning.collectAsStateWithLifecycle()
    val reasoningTiming by viewModel.reasoningTiming.collectAsStateWithLifecycle()
    val preparingTool by viewModel.preparingTool.collectAsStateWithLifecycle()
    val preparingToolProgress by viewModel.preparingToolProgress.collectAsStateWithLifecycle()

    // 缓冲流式文本与思考过程：在流式结束到落库派发之间的窗口里撑住底部气泡，避免空白闪回。
    var retainedStreamingText by remember { mutableStateOf<String?>(null) }
    var retainedStreamingReasoning by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(currentSessionId) {
        retainedStreamingText = null
        retainedStreamingReasoning = null
    }

    val lastAssistantMsg = remember(messages) { messages.lastOrNull { it.role == MessageRole.ASSISTANT } }
    val isAssistantSettled = lastAssistantMsg != null && run {
        val currentText = streamingText ?: retainedStreamingText
        val currentReasoning = streamingReasoning ?: retainedStreamingReasoning
        val textSettled = currentText.isNullOrBlank() ||
            (lastAssistantMsg.content.trimStart().startsWith(currentText.trimStart().take(20)) &&
                lastAssistantMsg.content.length >= currentText.length)
        val reasoningSettled = currentReasoning.isNullOrBlank() ||
            (lastAssistantMsg.reasoning?.trimStart()?.startsWith(currentReasoning.trimStart().take(20)) == true)
        textSettled && reasoningSettled
    }

    LaunchedEffect(streamingText, isAssistantSettled) {
        val st = streamingText
        if (st != null && st.hasVisibleContent()) {
            retainedStreamingText = st
        } else if (isAssistantSettled) {
            retainedStreamingText = null
        }
    }

    LaunchedEffect(streamingReasoning, isAssistantSettled) {
        val sr = streamingReasoning
        if (sr != null && sr.hasVisibleContent()) {
            retainedStreamingReasoning = sr
        } else if (isAssistantSettled) {
            retainedStreamingReasoning = null
        }
    }

    val lastMessage = messages.lastOrNull()
    LaunchedEffect(isBusy, lastMessage?.id) {
        retainedStreamingText = null
        retainedStreamingReasoning = null
    }

    // 内容长度变化时通知外层补一次贴底校准，覆盖无动画帧的间隙。
    LaunchedEffect(streamingText?.length, streamingReasoning?.length) {
        if (streamingText != null || streamingReasoning != null) {
            onStreamingContentChanged()
        }
    }

    val displayStreamingText = if (isAssistantSettled) null else (streamingText ?: retainedStreamingText)
    val showStreaming = displayStreamingText?.hasVisibleContent() == true
    val displayStreamingReasoning = if (isAssistantSettled) null else (streamingReasoning ?: retainedStreamingReasoning)
    val showReasoning = displayStreamingReasoning?.hasVisibleContent() == true

    val typewriter = rememberTypewriterStreamingText(
        text = displayStreamingText ?: "",
        active = streamingText != null,
        sessionKey = currentSessionId
    )
    val typewriterReasoning = rememberTypewriterStreamingText(
        text = displayStreamingReasoning ?: "",
        active = streamingReasoning != null && streamingText == null,
        sessionKey = currentSessionId
    )

    val thinkingLabel = toolStatusLabel(activeToolName, preparingToolProgress)

    val showThinking = !showStreaming && !isCompacting && isBusy && !pendingPermissionActive &&
        !pendingQuestionActive && (!showReasoning || preparingTool != null)
    val showRetrying = retryState != null && isBusy && !isCompacting && !showStreaming && !showReasoning
    val showQueued = requestQueueState != null && isBusy && !isCompacting && !showStreaming && !showReasoning
    val showKeySwitched = keySwitchState != null && isBusy && !isCompacting && !showStreaming && !showReasoning
    val tailKind = when {
        showStreaming -> TailKind.STREAMING
        isCompacting -> TailKind.COMPACTING
        showQueued -> TailKind.QUEUED
        showKeySwitched -> TailKind.KEY_SWITCHED
        showRetrying -> TailKind.RETRYING
        showThinking -> TailKind.THINKING
        else -> TailKind.NONE
    }

    Column(modifier = Modifier.fadeOnChange(tailKind)) {
        if (showReasoning) {
            val reasoningLive = reasoningTiming != null && reasoningTiming?.second == null &&
                !showStreaming && preparingTool == null
            ReasoningBubble(
                text = typewriterReasoning.text,
                cache = markdownCache,
                showTimer = reasoningLive,
                durationMs = reasoningTiming?.let { (start, end) -> end?.minus(start) },
                timerStartMs = reasoningTiming?.first,
                preRendered = true,
                sessionKey = currentSessionId,
                live = reasoningLive,
                expandedOverride = reasoningExpandedOverride,
                onExpandedChange = onReasoningExpandedChange,
            )
        }
        when (tailKind) {
            TailKind.THINKING -> ThinkingBubble(label = thinkingLabel)
            TailKind.STREAMING -> StreamingBubble(text = typewriter.text, cache = markdownCache)
            TailKind.QUEUED -> ThinkingBubble(
                label = stringResource(
                    R.string.chat_status_request_queued,
                    requestQueueState?.requestsAhead ?: 1
                )
            )
            TailKind.COMPACTING -> CompactionProgressBubble()
            TailKind.RETRYING -> {
                val rs = retryState
                if (rs != null) RetryingBubble(rs.attempt, rs.maxRetries, rs.error) else Box(Modifier)
            }
            TailKind.KEY_SWITCHED -> {
                val ks = keySwitchState
                if (ks != null) KeySwitchedBubble(ks.newIndex, ks.total) else Box(Modifier)
            }
            TailKind.NONE -> Box(Modifier)
        }
    }
}

private const val TOOL_SCREEN_LIMIT = 8

internal class FloatingToolSelection(messages: List<AgentUIMessage>, pinned: AgentUIMessage?) {
    private val recent = messages.asReversed().asSequence().filter { it.role == MessageRole.TOOL }
        .take(TOOL_SCREEN_LIMIT).toList().asReversed()
    private val pinnedIndex = recent.indexOfFirst { it.id == pinned?.id }
    val pages = if (pinned != null && pinnedIndex < 0) {
        listOf(pinned) + recent.takeLast(TOOL_SCREEN_LIMIT - 1)
    } else recent
    val selectedIndex = if (pinned == null) pages.lastIndex else pinnedIndex.coerceAtLeast(0)

    fun pinForPage(index: Int): AgentUIMessage? = pages[index].takeUnless { index == pages.lastIndex }
}

/**
 * 下沉后的底部「小屏幕」工具条宿主：自行订阅 `runningTool` 实时输出，隔离高频 stdout 刷新，
 * 同时管理用户手动收起 / 新工具运行自动展开的生命周期。
 */
@Composable
internal fun FloatingToolScreenHost(
    viewModel: AIAgentViewModel,
    currentSessionId: String?,
    messages: List<AgentUIMessage>,
    onOpenDetail: (String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val runningTool by viewModel.runningTool.collectAsStateWithLifecycle()
    // 只额外保留一条消息引用，滑窗滚过它以后不必每次遍历整段会话。
    var pinned by remember(currentSessionId) { mutableStateOf<AgentUIMessage?>(null) }
    val selection = remember(messages, pinned) { FloatingToolSelection(messages, pinned) }
    val selected = selection.pages.getOrNull(selection.selectedIndex)
    if (pinned != null && selected != null && selected !== pinned) {
        SideEffect { pinned = selected }
    }
    // 本轮有工具调用时（包含 AI 已开始吐字但仍属于本轮的场景）保留小屏幕可见，不再一吐字就闪没。
    val currentTurnHasTool = remember(messages) {
        for (i in messages.lastIndex downTo 0) {
            val msg = messages[i]
            if (msg.isTurnHead()) return@remember false
            if (msg.role == MessageRole.TOOL) return@remember true
        }
        false
    }
    val anyToolRunning = runningTool.isNotEmpty()
    val latestRunningToolId = runningTool.lastOrNull()?.messageId
    var minimized by remember(currentSessionId) { mutableStateOf(false) }
    var lastAutoExpandedId by remember(currentSessionId) { mutableStateOf<String?>(null) }

    // 有新的工具开始运行时自动重新展开；用户主动点收起后，在没有新工具接力前保持收起。
    LaunchedEffect(latestRunningToolId) {
        if (latestRunningToolId != null && latestRunningToolId != lastAutoExpandedId) {
            minimized = false
            lastAutoExpandedId = latestRunningToolId
        }
    }
    // 本轮没有任何工具且也没有正在跑的工具时复位收起态，为下一轮做好准备。
    LaunchedEffect(currentTurnHasTool, anyToolRunning) {
        if (!currentTurnHasTool && !anyToolRunning) {
            minimized = false
            lastAutoExpandedId = null
        }
    }

    if (selected == null || (!anyToolRunning && !currentTurnHasTool && pinned == null)) return
    key(currentSessionId, selected.id) {
        FloatingToolStatusBar(
            selection = selection,
            onPin = { pinned = it },
            liveOutputFor = { id -> runningTool.firstOrNull { it.messageId == id }?.text },
            onOpenDetail = onOpenDetail,
            onStop = onStop,
            minimized = minimized,
            onMinimizedChange = { minimized = it },
            browserPool = viewModel.browserTabPool,
            vdCapture = { viewModel.captureVdFrame(it) },
            modifier = modifier,
        )
    }
}
