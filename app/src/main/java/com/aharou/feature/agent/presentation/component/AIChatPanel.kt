package com.aharou.feature.agent.presentation.component

import android.content.ClipData
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.platform.LocalContext
import com.aharou.feature.agent.presentation.component.FileMentionMenu
import com.aharou.feature.agent.presentation.SharedIntakeEntryPoint
import dagger.hilt.android.EntryPointAccessors
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.ImageViewerHost
import com.aharou.core.ui.LocalInlineTagRegistry
import com.aharou.core.ui.LocalImageViewer
import com.aharou.core.ui.WindowWidthClass
import com.aharou.core.ui.readableContentMaxWidth
import com.aharou.core.ui.windowWidthClassOf
import com.aharou.core.util.FileLogger
import com.aharou.core.util.MemoryTrimmer
import com.aharou.core.ui.rememberImageViewerState
import com.aharou.core.ui.rememberViewerDecodeSpec
import com.aharou.feature.agent.domain.tool.question.UserQuestionAnswer
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.AgentUIState
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.QueuedRequest
import com.aharou.feature.music.presentation.MusicChatPlayer
import com.aharou.feature.agent.presentation.WorkflowStatus
import com.aharou.feature.agent.presentation.REASONING_CONTENT_TYPE
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.agent.presentation.leadingHeadSessionKey
import com.aharou.feature.agent.presentation.turnKeyOf
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import com.aharou.feature.voice.presentation.ReadAloudViewModel
import com.aharou.feature.voice.presentation.VoiceSpeaker
import com.aharou.feature.settings.presentation.ChatSettingsViewModel
import com.aharou.feature.settings.domain.model.DashboardContext
import com.aharou.feature.settings.domain.model.ProviderDashboardState
import com.aharou.feature.settings.domain.model.modelMetadataKey
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull


/** 悬浮层（横幅/面板/输入框）与最后一条消息的间距。 */
private val FLOATING_LAYER_GAP_DP = 8.dp

/**
 * 贴底校准的死区（dp）：最后内容底部超出安全区不足这一档时不动视口。
 *
 * 流式追加与 Markdown 异步重排会让内容底部在亚像素~数像素量级来回动，此前按 2px 容差逐帧
 * `scrollToItem(末尾)` 回锚点，实际表现是「刚补下去又被顶回来」的反向抖动；死区把它放宽到
 * 一次追加自然盖过的量级，每次也只按超出量平移（见 `calibrateToAnchor`），不再跳回固定锚点。
 */
private val AUTO_SCROLL_DEADBAND_DP = 8.dp

/** AI 收工后继续逐帧校准的时长（ms）：md 异步解析仍可能改高度，不能一停就收手。 */
private const val CALIBRATE_TAIL_MS = 1_200L

/** 一次滚动手势的起点：外层视口锚点 + 手势前的贴底跟随态。 */
private data class ScrollGestureStart(val index: Int, val offset: Int, val following: Boolean)

/** 消息未就绪时延迟多久才显示加载提示（ms）：本地读库很快，立即显示反而闪。 */
private const val MESSAGES_LOADING_HINT_DELAY_MS = 220L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AIChatPanel(
    viewModel: AIAgentViewModel,
    onNavigateToTerminal: () -> Unit = {},
    onNavigateToGit: () -> Unit = {},
    onNavigateToBrowser: () -> Unit = {},
    onNavigateToShared: () -> Unit = {},
    settingsViewModel: ChatSettingsViewModel? = null,
    onOpenDrawer: () -> Unit,
    showMenuButton: Boolean = true,
    /** 大屏右栏当前开的是终端 / Git 时，顶栏对应图标高亮。 */
    terminalActive: Boolean = false,
    gitActive: Boolean = false,
    browserActive: Boolean = false,
    currentFile: String? = null,
    selectedCode: String? = null,
    onboardingStep: OnboardingStep? = null,
    onSelectModelInOnboarding: (() -> Unit)? = null,
    onDismissModelSheetInOnboarding: (() -> Unit)? = null,
    /** 插件入口（顶栏菜单）；null 表示不展示。 */
    pluginHost: com.aharou.feature.plugin.presentation.PluginHostState? = null,
    modifier: Modifier = Modifier
) {
    val agentState by viewModel.agentState.collectAsStateWithLifecycle()
    val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()
    val messages = messagesState.messages

    ToolComputerSheetHost(viewModel, messages)
    val runningTools = rememberRunningToolSummary(viewModel)
    val runningToolIds = runningTools.messageIds

    // [Aharou] 配置通道：写入前的用户确认弹窗（120 秒窗口）
    val pendingConfigChange by com.aharou.core.config.confirm.ConfigConfirmationGate.pending
        .collectAsStateWithLifecycle()
    pendingConfigChange?.let { change ->
        ConfigConfirmDialog(
            change = change,
            onApprove = { com.aharou.core.config.confirm.ConfigConfirmationGate.userApprove(change.items) },
            onReject = { com.aharou.core.config.confirm.ConfigConfirmationGate.userReject() },
        )
    }

    val pendingScroll by viewModel.pendingScrollMessage.collectAsStateWithLifecycle()

    val currentSessionId by viewModel.currentSessionId.collectAsStateWithLifecycle()
    // 软打断后 agentState 立即回到 Idle，但协程仍在后台跑当前这一步；长按强打断的入口要靠它保底。
    val activeAgentSessions by viewModel.activeAgentSessions.collectAsStateWithLifecycle()
    val messageEntryDelays = rememberMessageEntryDelays(currentSessionId, messagesState)
    val currentSessionState by viewModel.currentSessionState.collectAsStateWithLifecycle()
    val currentSession = currentSessionState
    val sessionInputTokens = currentSession?.totalInputTokens ?: 0
    val sessionOutputTokens = currentSession?.totalOutputTokens ?: 0
    val sessionLastInputTokens = currentSession?.lastInputTokens ?: 0
    val contextUsages by viewModel.contextUsages.collectAsStateWithLifecycle()
    val messagesReady = messagesState.loaded && messagesState.sessionId == currentSessionId
    val preparingTool by viewModel.preparingTool.collectAsStateWithLifecycle()
    val activeToolName = runningTools.activeName ?: preparingTool
    // 轮头说粗粒度，底部细粒度进度已下沉到 StreamingTailHost，避免流式期间拖累主面板全量重组。
    val turnLiveLabel = activeToolName?.let { stringResource(toolRunningLabelRes(it)) } ?: stringResource(R.string.chat_status_thinking)
    val pendingPermission by viewModel.pendingToolPermission.collectAsStateWithLifecycle()
    val pendingBatch by viewModel.pendingPermissionBatch.collectAsStateWithLifecycle()
    val pendingPermissionSessionTitle by viewModel.pendingToolPermissionSessionTitle.collectAsStateWithLifecycle()
    val pendingQuestion by viewModel.pendingUserQuestion.collectAsStateWithLifecycle()
    val currentTodoItems by viewModel.currentSessionTodoItems.collectAsStateWithLifecycle()
    val queuedRequests by viewModel.queuedRequests.collectAsStateWithLifecycle()
    val targetRewindMessageId by viewModel.targetRewindMessageId.collectAsStateWithLifecycle()
    val allProviders = settingsViewModel?.providers?.collectAsStateWithLifecycle()?.value.orEmpty()
    val providers = remember(allProviders) { allProviders.filter { it.isEnabled } }
    val modelMetadata = settingsViewModel?.modelMetadata?.collectAsStateWithLifecycle()?.value.orEmpty()
    val sessionProviderModel by viewModel.currentSessionProviderModel.collectAsStateWithLifecycle()
    val defaultProviderId = settingsViewModel?.defaultModelProviderId?.collectAsStateWithLifecycle()?.value ?: ""
    val defaultModelName = settingsViewModel?.defaultModel?.collectAsStateWithLifecycle()?.value ?: ""
    val activeProvider = remember(providers, defaultProviderId, defaultModelName, sessionProviderModel) {
        val defaultFallbackProvider = providers.find { it.id == defaultProviderId }
            ?.takeIf { it.hasUsableApiKey }
            ?.let { if (defaultModelName.isNotBlank() && defaultModelName in it.models) it.copy(selectedModel = defaultModelName) else it }
        val (boundProviderId, boundModel) = sessionProviderModel
        if (!boundProviderId.isNullOrBlank()) {
            // 与 workflow.resolveProviderConfig 保持一致：绑定 provider 须启用且已填 apiKey，否则回退默认模型
            providers.find { it.id == boundProviderId }
                ?.takeIf { it.hasUsableApiKey }
                // 绑定模型已被移出列表时绑定失效，回退默认模型（与 workflow.resolveProviderConfig 一致）
                ?.takeIf { boundModel.isNullOrBlank() || boundModel in it.models }
                ?.let {
                    if (!boundModel.isNullOrBlank()) it.copy(selectedModel = boundModel) else it
                } ?: defaultFallbackProvider
        } else {
            defaultFallbackProvider
        }
    }
    // 会话绑定的工作区：手打对话也按会话走，不跟界面上选中的工作区
    val projectRoot by viewModel.currentSessionWorkspace.collectAsStateWithLifecycle()
    val currentMode by viewModel.currentSessionMode.collectAsStateWithLifecycle()
    val slashCommands by viewModel.slashCommands.collectAsStateWithLifecycle()

    // 朗读：气泡上的喇叭按钮读这一条；开了自动朗读时，每条回复落地就念
    val readAloudViewModel: ReadAloudViewModel = hiltViewModel()
    StreamingReadAloudHost(viewModel, readAloudViewModel)
    val readingText by readAloudViewModel.currentText.collectAsStateWithLifecycle()
    // 对话模式：聊天页双方消息都以语音条呈现
    val voiceMode by readAloudViewModel.chatVoiceMode.collectAsStateWithLifecycle()
    // 输入草稿只认 ViewModel 这一份：本地 remember 活不过切页，双份必然对不上。
    val inputText by viewModel.inputDraft.collectAsStateWithLifecycle()
    val fileMentionState by viewModel.fileMentionState.collectAsStateWithLifecycle()
    // 输入 "/" 打开命令菜单时重扫技能，反映磁盘上技能的增删改。
    LaunchedEffect(inputText) {
        if (inputText == "/") viewModel.refreshSlashCommands()
        viewModel.requestFileMention(inputText)
    }
    // 附件状态由 ViewModel 持有：分享文件是跨 Activity 投递的，而 remember 局部状态
    // 活不过面板的重组窗口（冷启动时 _currentSessionId 还没就绪），表现为「点了插入，
    // 当次不显示；退出重进才出现」。切换会话时的清空也已在 VM 里接管。
    // 这里刻意不用 collectAsStateWithLifecycle：分享是外部 App 发来的，投递时机不受本进程控制。
    // 实测在同一组合里并列两条订阅时，裸 collect 收到了 emit 而绑 lifecycle 的那个没有。
    val pendingAttachments by viewModel.pendingAttachments.collectAsState()
    val pastedTexts by viewModel.pastedTexts.collectAsStateWithLifecycle()
    LaunchedEffect(pendingAttachments) {
        FileLogger.i("ChatAttachDbg", "附件状态变化 -> ${pendingAttachments.size} 项：${pendingAttachments.joinToString { it.fileName }}")
    }
    // 外部分享进来的文件（ACTION_SEND）：MainActivity 已拷进工作区，这里并入附件列表。
    val appContext = LocalContext.current.applicationContext
    val inlineTagRegistry = rememberChatInlineTagRegistry()
    val sharedIntakeHolder = remember(appContext) {
        EntryPointAccessors.fromApplication(appContext, SharedIntakeEntryPoint::class.java)
            .sharedIntakeHolder()
    }
    LaunchedEffect(sharedIntakeHolder) {
        sharedIntakeHolder.pending.collect { items ->
            if (items.isNotEmpty()) {
                val taken = sharedIntakeHolder.consume()
                viewModel.addSharedAttachments(taken)
                FileLogger.i("ChatAttachDbg", "分享并入 ${taken.size} 项，现 ${viewModel.pendingAttachments.value.size} 项")
            }
        }
    }
    // 上传串行化：两次上传并发时，下面 pendingAttachments 的「读-改-写」会互相覆盖，
    // 表现为先选的附件预览凭空消失（文件其实已上传成功）。
    val attachmentUploadMutex = remember { Mutex() }
    var uploadingCount by remember { mutableStateOf(0) }
    var messageForMenu by remember { mutableStateOf<AgentUIMessage?>(null) }
    var editingMessage by remember { mutableStateOf<AgentUIMessage?>(null) }
    var queuedEditing by remember { mutableStateOf<QueuedRequest?>(null) }
    val listState = rememberLazyListState()
    // 消息未就绪时的加载提示：本地读库通常几十毫秒，立刻显示反而闪一下，等一小会儿还没就绪才提示。
    var showMessagesLoading by remember(currentSessionId) { mutableStateOf(false) }
    LaunchedEffect(currentSessionId, messagesReady) {
        if (messagesReady) {
            showMessagesLoading = false
            return@LaunchedEffect
        }
        delay(MESSAGES_LOADING_HINT_DELAY_MS)
        showMessagesLoading = true
    }
    // 贴底滚动留白：首帧测量前用兜底值（约输入框 + 间距），实测悬浮层高度后改为动态值，
    // 横幅/面板/输入框任何形态下最后一条消息都停在悬浮层上方不被遮挡。
    val inputBarBottomReserveDp = 156.dp
    var floatingLayerHeightPx by remember { mutableStateOf(0) }
    val inputBarReservePx = with(LocalDensity.current) {
        (if (floatingLayerHeightPx > 0) floatingLayerHeightPx + FLOATING_LAYER_GAP_DP.toPx()
        else inputBarBottomReserveDp.toPx()).toInt()
    }
    val markdownCache = remember { MarkdownRenderCache() }
    DisposableEffect(markdownCache) {
        val listener = MemoryTrimmer.Listener { level -> markdownCache.trim(level) }
        MemoryTrimmer.register(listener)
        onDispose { MemoryTrimmer.unregister(listener) }
    }
    // 工具调用（分组头 / 单条工具行）的手动展开态：放在 ViewModel 里，切页、滚出视口回收后仍保留。
    // key = 分组 key（`toolgroup:<组内首条消息 id>`）或单条消息 id。
    val toolExpansionOverrides = viewModel.toolExpansionOverrides
    // derivedStateOf 仅在对应 SnapshotStateMap 内容实际变化时才重建不可变快照，避免流式每帧顶层重组时无谓复制 3 份 Map。
    val toolGroupOverrideSnapshot by remember(toolExpansionOverrides) {
        derivedStateOf { toolExpansionOverrides.toMap() }
    }
    // 整轮折叠的手动展开态，同款快照。
    val turnExpansionOverrides = viewModel.turnExpansionOverrides
    val turnOverrideSnapshot by remember(turnExpansionOverrides) {
        derivedStateOf { turnExpansionOverrides.toMap() }
    }
    // 思考卡片的展开态，同款快照。
    val reasoningExpansionOverrides = viewModel.reasoningExpansionOverrides
    val reasoningOverrideSnapshot by remember(reasoningExpansionOverrides) {
        derivedStateOf { reasoningExpansionOverrides.toMap() }
    }
    // 流式思考尚未落库：它还没有消息 id，展开态先记在会话级的临时 key 下，落库时由 ViewModel 迁过去。
    val streamingReasoningKey = viewModel.streamingReasoningKey(currentSessionId)
    // 会话级「消息 id → 轮 key」：分页把轮首补进来时沿用旧 key，整轮展开选择与列表锚点不丢。
    val turnKeys = viewModel.turnKeysOf(currentSessionId)
    LaunchedEffect(currentSessionId, messages) {
        val sid = currentSessionId ?: return@LaunchedEffect
        viewModel.reconcileTurnKeys(sid, messages)
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    val isBusy = agentState is AgentUIState.Loading || agentState is AgentUIState.Streaming
    // 拆块 + 工具分组：超长助手消息展开成多条有界 item（单条滚动轴、外观连续），
    // 连续的工具调用折成一个「N 次工具调用」分组；chatItems 的顺序即 LazyColumn item 顺序。
    // 提到这里（而不是 LazyColumn 分支内）是因为 isFarFromBottom 的「布局是否对应当前消息」判定
    // 需要它：分组会让 item 数 ≠ 消息数 + 1，不能再拿消息数当期望值。
    // 过程项无论多短都平铺成独立 item（见 flattenTurnProcesses）：追加工具调用不再切换列表结构，
    // 点开的长过程不会因为又跑了几个工具而整块跳走。
    // [keepSubAgentCardsVisible] 把被折叠掉的子代理派发卡片补回顶层：卡片不随整轮过程折叠。
    // 末轮且 agent 忙 = 当前正在跑的那一轮：它的折叠头默认展开（显示「执行中」），收工后自动收起。
    // 消息窗口只装最近 SIDE 条：长一轮会把轮首用户消息挤出窗口，那一轮只剩无轮首的 leading 尾巴，
    // 此时得按 turnKeys 上的轮 key（或会话级 leading key）认，不能再用 user 消息找不到就判成不在跑。
    val activeTurnKey = remember(messages, isBusy, turnKeys, currentSessionId) {
        if (!isBusy) {
            null
        } else {
            val headIndex = messages.indexOfLast { it.isTurnHead() }
            if (headIndex >= 0) {
                val head = messages[headIndex]
                turnKeys[head.id]
                    ?: messages.subList(headIndex + 1, messages.size).firstNotNullOfOrNull { turnKeys[it.id] }
                    ?: turnKeyOf(head.id)
            } else {
                messages.lastOrNull()?.let { turnKeys[it.id] }
                    ?: currentSessionId?.let(::leadingHeadSessionKey)
            }
        }
    }
    // 取消态没有落库记录（历史里查不到），只能由实时状态指认，而且只对刚收工的那一轮有意义。
    val cancelledTurnKey = remember(messages, agentState, isBusy) {
        val status = (agentState as? AgentUIState.Result)?.status
        if (isBusy || status != WorkflowStatus.CANCELLED) null
        else messages.lastOrNull { it.isTurnHead() }?.let { turnKeyOf(it.id) }
    }
    val toolFoldHoldBack = remember(currentSessionId) { ToolFoldHoldBack() }
    val chatItems = rememberChatRenderItems(
        messages = messages,
        groupOverrides = toolGroupOverrideSnapshot,
        turnOverrides = turnOverrideSnapshot,
        activeTurnKey = activeTurnKey,
        cancelledTurnKey = cancelledTurnKey,
        sessionId = currentSessionId,
        turnKeys = turnKeys,
        holdBackGroupKeys = toolFoldHoldBack.heldKeys,
    )
    // 每轮任务的总耗时、token 合计与操作行归属合并在单次计算里完成，减少对 messages 的重复遍历。
    val turnMetadata = remember(messages, isBusy) {
        computeTurnMessageMetadata(messages, lastTurnFinished = !isBusy)
    }
    val taskDurations = turnMetadata.taskDurations
    val turnUsages = turnMetadata.turnUsages
    val actionableMessageIds = turnMetadata.actionableMessageIds
    val reasoningDurations = viewModel.reasoningDurations
    val toolDurations = viewModel.toolDurations
    val activeModel = activeProvider?.effectiveModel.orEmpty()
    val activeModelMetadata = activeProvider?.let { modelMetadata[modelMetadataKey(it.id, activeModel)] }
    val canUploadFiles = projectRoot.isNotBlank() && activeModelMetadata?.supportsTools == true
    val canUploadImages = projectRoot.isNotBlank()
    val reasoningEffort by viewModel.currentSessionReasoningEffort.collectAsStateWithLifecycle()
    val fastMode = currentSession?.fastMode == true

    val providerDashboards by (settingsViewModel?.providerDashboards?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(emptyMap()) })
    val currentDashboardState = activeProvider?.let { providerDashboards[it.id] } ?: ProviderDashboardState.Idle

    // 余额/待办面板展开状态：展开时叠加面板联动折叠，避免输入框被双重顶开
    var dashboardExpanded by rememberSaveable { mutableStateOf(false) }
    var todoExpanded by rememberSaveable { mutableStateOf(false) }
    // 面板输入框的值按会话隔离：切会话就清空，避免上一会话填的值串到新会话。
    // 用 remember 而非 rememberSaveable：Map 不能直接进 Bundle，面板输入本来就是临时值。
    var dashboardInputs by remember(currentSessionId) { mutableStateOf(emptyMap<String, String>()) }
    // ProviderDashboardBar 仅在有面板脚本的 provider 下渲染（见 ChatInputBar）。无该栏时
    // dashboardExpanded 可能残留 true：面板曾展开后随 provider 切换/脚本移除而卸载，LaunchedEffect
    // 上报链路中断无法复位，直接拿它做 forceCollapse 会把授权/询问/计划面板永久压成收起态。
    // 故叠加可见性，只在面板当前可见且展开时才折叠叠加面板。
    val dashboardBarVisible = activeProvider?.dashboardScriptPath?.isNotBlank() == true
    val dashboardCollapseActive = (dashboardExpanded && dashboardBarVisible) || (todoExpanded && currentTodoItems.isNotEmpty())

    fun buildDashboardContext(
        lastInput: Int = 0,
        lastOutput: Int = 0,
        lastCached: Int = 0,
        refreshReason: String = "",
        buttonTitle: String = "",
        buttonValue: String = ""
    ): DashboardContext {
        val curSessionId = currentSessionId.orEmpty()
        val agentStateStr = when (agentState) {
            is AgentUIState.Idle -> "idle"
            is AgentUIState.Loading -> "loading"
            is AgentUIState.Streaming -> "streaming"
            is AgentUIState.Result -> "result"
            is AgentUIState.Error -> "error"
        }
        // 手动刷新从最近回复取值；实时事件中的零命中不能被上一条回复覆盖。
        val lastTokenMsg = messages.asReversed().firstOrNull {
            it.role == MessageRole.ASSISTANT && (it.inputTokens > 0 || it.outputTokens > 0)
        }
        val effLastInput = if (lastInput > 0) lastInput else (lastTokenMsg?.inputTokens ?: 0)
        val effLastOutput = if (lastOutput > 0) lastOutput else (lastTokenMsg?.outputTokens ?: 0)
        val effLastCached = if (lastInput > 0 || lastOutput > 0) lastCached else (lastTokenMsg?.cachedInputTokens ?: 0)
        return DashboardContext(
            model = activeModel,
            // 面板脚本在容器内执行，工作区路径必须是容器视角（~/workspace）；宿主真实路径在容器内不存在
            workspacePath = WorkspacePathMapper.CONTAINER_ROOT,
            workspaceName = if (projectRoot.isNotBlank()) File(projectRoot).name else "",
            sessionId = curSessionId,
            lastInputTokens = effLastInput,
            lastOutputTokens = effLastOutput,
            lastCachedTokens = effLastCached.coerceAtLeast(0),
            totalInputTokens = currentSession?.totalInputTokens ?: 0,
            totalOutputTokens = currentSession?.totalOutputTokens ?: 0,
            contextUsedTokens = contextUsages[currentSessionId]?.takeIf { sessionLastInputTokens > 0 || isBusy }?.inputTokens ?: sessionLastInputTokens,
            contextLimitTokens = activeModelMetadata?.let { com.aharou.feature.settings.domain.model.ModelContextPolicy.effectiveInputBudget(it) } ?: 0,
            modelContextTokens = activeModelMetadata?.contextTokens ?: 0,
            modelMaxInputTokens = activeModelMetadata?.inputTokens ?: 0,
            modelMaxOutputTokens = activeModelMetadata?.outputTokens ?: 0,
            modelInputCostUsdPerM = activeModelMetadata?.inputCostUsdPerM ?: 0.0,
            modelOutputCostUsdPerM = activeModelMetadata?.outputCostUsdPerM ?: 0.0,
            modelCacheReadCostUsdPerM = activeModelMetadata?.cacheReadCostUsdPerM ?: 0.0,
            modelSupportsTools = activeModelMetadata?.supportsTools ?: false,
            modelSupportsVision = activeModelMetadata?.supportsVision ?: false,
            modelSupportsReasoning = activeModelMetadata?.supportsReasoning ?: false,
            messageCount = messages.size,
            agentState = agentStateStr,
            sessionMode = currentMode.name.lowercase(),
            // 「默认」档没有 apiValue，环境变量给空串（仪表盘脚本据此判断未指定档位）。
            reasoningEffort = reasoningEffort.apiValue.orEmpty(),
            refreshReason = refreshReason,
            buttonTitle = buttonTitle,
            buttonValue = buttonValue,
            inputs = dashboardInputs
        )
    }

    // 首次进入、切换提供商、切换脚本路径或切换会话时拉取一次面板。
    // 会话切换时等 currentSession / messages 都落到新会话（sessionReady）再刷新：
    // 否则 buildDashboardContext 读到的是切换瞬间的旧会话快照，面板会显示旧数据或空 token。
    val sessionReady = currentSession?.id == currentSessionId && messagesReady
    LaunchedEffect(activeProvider?.id, activeProvider?.dashboardScriptPath, currentSessionId, sessionReady) {
        val provider = activeProvider ?: return@LaunchedEffect
        if (provider.dashboardScriptPath.isBlank()) return@LaunchedEffect
        if (!sessionReady) return@LaunchedEffect
        val context = buildDashboardContext(refreshReason = "session")
        settingsViewModel?.refreshProviderDashboard(provider, context = context, force = true)
    }

    // 每次单次 LLM 请求返回时，立即带上最新 Token 与上下文实时刷新面板
    // 注意：LaunchedEffect(Unit) 只启动一次，collect 闭包会捕获首次组合时的变量快照，
    // 必须用 rememberUpdatedState 取最新值，否则会话累计 Token/消息数等永远停留在旧值。
    val latestBuildDashboardContext by rememberUpdatedState(
        { lastInput: Int, lastOutput: Int, lastCached: Int, refreshReason: String ->
            buildDashboardContext(lastInput, lastOutput, lastCached, refreshReason)
        }
    )
    val latestActiveProvider by rememberUpdatedState(activeProvider)
    LaunchedEffect(Unit) {
        // 流式响应期间每个 chunk 都会产生一个 llmCallEvent。以前每个事件都 force 跑一遍面板脚本，
        // 而脚本要起 proot 进程，一两秒一遍会把主线程拖到 ANR（实测 2026-09-30 23:56 触发过）。
        // 这里做节流：同一轮里最多每 4 秒跑一次，脚本本身仍按需刷新。
        val minGapMs = 4_000L
        var lastPanelRefreshAt = 0L
        viewModel.llmCallEvents.collect { callEvent ->
            val provider = latestActiveProvider ?: return@collect
            if (provider.dashboardScriptPath.isBlank()) return@collect
            val now = System.currentTimeMillis()
            if (now - lastPanelRefreshAt < minGapMs) return@collect
            lastPanelRefreshAt = now
            val context = latestBuildDashboardContext(
                callEvent.inputTokens,
                callEvent.outputTokens,
                callEvent.cachedTokens,
                "llm"
            )
            settingsViewModel?.refreshProviderDashboard(provider, context = context, force = true)
        }
    }

    // AI 一轮任务完成后刷新面板：让脚本拿到最终 agentState（result/idle/error），
    // 否则面板状态会一直停在「生成中」。busy→非busy 每轮只发生一次（Result 后再置 Idle 属
    // 非busy→非busy，不会重复触发），故这里触发的刷新恰好落在最终状态上。
    var lastAgentStateForPanel by remember { mutableStateOf<AgentUIState?>(null) }
    LaunchedEffect(agentState) {
        val prev = lastAgentStateForPanel
        lastAgentStateForPanel = agentState
        val wasBusy = prev is AgentUIState.Loading || prev is AgentUIState.Streaming
        val nowDone = agentState !is AgentUIState.Loading && agentState !is AgentUIState.Streaming
        if (wasBusy && nowDone) {
            val provider = latestActiveProvider ?: return@LaunchedEffect
            if (provider.dashboardScriptPath.isBlank()) return@LaunchedEffect
            val context = latestBuildDashboardContext(0, 0, 0, "done")
            settingsViewModel?.refreshProviderDashboard(provider, context = context, force = true)
        }
    }

    LaunchedEffect(activeProvider?.type, activeModel) {
        val provider = activeProvider ?: return@LaunchedEffect
        if (activeModel.isNotBlank()) {
            settingsViewModel?.resolveModelMetadata(provider.id, provider.type, listOf(activeModel))
        }
    }

    // 主页模型选择面板复用 ModelSelectionSheet，能力 Tag 依赖全量模型元数据；
    // 仅 resolve 当前激活模型会导致未选过的模型无 Tag（设置页进入时已全量加载，主页补齐）。
    // providers 异步加载，首次组合时为空，需等非空后再解析（providers 后续变化也会触发，成本低有缓存）。
    LaunchedEffect(providers) {
        if (providers.isNotEmpty()) {
            settingsViewModel?.loadAllModelMetadata()
        }
    }

    fun removePendingAttachment(index: Int) {
        viewModel.removePendingAttachmentAt(index)
    }

    fun handlePickedAttachments(uris: List<Uri>, images: Boolean) {
        if (uris.isEmpty()) return
        if (projectRoot.isBlank()) {
            Toast.makeText(context, emptyWorkspaceMessage(context), Toast.LENGTH_SHORT).show()
            return
        }
        if (!hasAttachmentSlots(pendingAttachments.size)) {
            Toast.makeText(context, maxAttachmentMessage(context, MAX_PENDING_ATTACHMENTS), Toast.LENGTH_SHORT).show()
            return
        }
        val selected = selectedAttachments(uris, pendingAttachments.size)
        scope.launch {
            var successCount = 0
            val failures = mutableListOf<String>()
            uploadingCount = selected.size
            try {
                // 整段上传串行化：避免并发上传时的读-改-写覆盖（见的 attachmentUploadMutex 注释）
                attachmentUploadMutex.withLock {
                    selected.forEach { uri ->
                        runCatching {
                            copyUriToWorkspace(context, uri, viewModel.fileAccess, includeImageData = images)
                        }.onSuccess { uploaded ->
                            viewModel.addPendingAttachments(listOf(uploaded.toPendingAttachment()))
                            successCount += 1
                        }.onFailure { error ->
                            failures += (error.message ?: uploadFallbackError(context))
                        }
                    }
                }
            } finally {
                uploadingCount = 0
            }
            // 结果提示：全失败展示首个错误；有文件被上限截断或上传失败时用 partial 文案；全成功用 success 文案。
            val skipped = uris.size - selected.size
            when {
                successCount == 0 && failures.isNotEmpty() ->
                    Toast.makeText(context, failures.first(), Toast.LENGTH_LONG).show()
                skipped > 0 || failures.isNotEmpty() ->
                    Toast.makeText(context, partialUploadMessage(context, successCount), Toast.LENGTH_LONG).show()
                else ->
                    Toast.makeText(context, uploadSuccessMessage(context, successCount), Toast.LENGTH_SHORT).show()
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        handlePickedAttachments(uris, images = false)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        handlePickedAttachments(uris, images = true)
    }

    val takePhoto = rememberChatCameraCapture { uri ->
        handlePickedAttachments(listOf(uri), images = true)
    }

    // 自动滚动跟随
    // 两个状态都必须 saveable：窄窗打开编辑器 / 终端 / Git / 设置都是全屏路由，聊天页整棵组合
    // 被 dispose。用普通 remember 的话返回时 positionedSession 归 null（当成换了会话重新贴底）、
    // followBottom 归 true（校准循环把恢复出的位置拉回底部），浏览历史的位置就丢了。
    var positionedSession by rememberSaveable { mutableStateOf<String?>(null) }
    var followBottom by rememberSaveable { mutableStateOf(true) }
    var userScrollGesture by remember { mutableStateOf(false) }
    var pointerDown by remember { mutableStateOf(false) }
    val selectionPause = remember(listState) { MessageSelectionPause() }
    var nestedFling by remember { mutableStateOf(false) }
    // 手势起点快照（见 [ScrollGestureStart]）：嵌套列表（工具输出面板、长文内滚）里的拖动不会移动外层
    // 视口，靠锚点没变就能认出来，据此不和「用户上滑看历史」混为一谈。
    var scrollGestureStart by remember { mutableStateOf<ScrollGestureStart?>(null) }
    val deadbandPx = with(LocalDensity.current) { AUTO_SCROLL_DEADBAND_DP.roundToPx() }
    var pagingDirection by remember(currentSessionId) { mutableStateOf<Boolean?>(null) }
    val userScrollConnection = remember(listState, currentSessionId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    if (!userScrollGesture) {
                        scrollGestureStart = ScrollGestureStart(
                            index = listState.firstVisibleItemIndex,
                            offset = listState.firstVisibleItemScrollOffset,
                            following = followBottom,
                        )
                    }
                    pagingDirection = available.y < 0f
                    userScrollGesture = true
                    followBottom = false
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                nestedFling = true
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                nestedFling = false
                return Velocity.Zero
            }
        }
    }

    // key 必须带上 inputBarReservePx：闭包捕获的是创建时的值，用无 key 的 remember 会让
    // 判定永远停在首帧的兜底留白（156dp）上，面板展开把悬浮层顶高后仍按旧安全区算。
    val latestMessagesState = rememberUpdatedState(messagesState)
    val isAtBottom by remember(inputBarReservePx, deadbandPx) {
        derivedStateOf {
            if (latestMessagesState.value.hasNewer) return@derivedStateOf false
            val layout = listState.layoutInfo
            // 列表还没测量（首帧、或消息未就绪期间 LazyColumn 未挂载）时 layoutInfo 为空、
            // canScrollForward 恒 false。此时不能判「在底部」——从别的页面返回的首帧会因此
            // 恢复跟随，把 listState 刚恢复出的滚动位置拉回底部。
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
                ?: return@derivedStateOf false
            if (!listState.canScrollForward) return@derivedStateOf true
            val lastIndex = layout.totalItemsCount - 1
            // 到底 = 最后内容底部停在安全区（悬浮层上沿）附近，而非视口底：
            // 判定更严格，避免用户拖走一小段后仍被判「在底部」而恢复跟随、立即被拉回。
            val safeBottom = layout.viewportEndOffset - inputBarReservePx
            lastVisible.index >= lastIndex &&
                (lastVisible.offset + lastVisible.size) <= safeBottom + deadbandPx
        }
    }

    // 手指抬起并停稳后才重新判定是否恢复跟随：拖动中 / 惯性未停时不动它（否则一次上滑会被
    // 逐帧解重判、反复抢回底部）。
    LaunchedEffect(pointerDown, userScrollGesture, nestedFling, listState.isScrollInProgress) {
        if (!pointerDown && userScrollGesture && !nestedFling && !listState.isScrollInProgress) {
            delay(150)
            val start = scrollGestureStart
            scrollGestureStart = null
            userScrollGesture = false
            // 外层视口根本没动 = 手指拖的是嵌套列表：恢复手势前的跟随态，不按「是否贴底」重算，
            // 否则贴底那一下会把视口拽回底部（嵌套拖动后弹回）。
            val movedOuter = start == null || start.index != listState.firstVisibleItemIndex ||
                start.offset != listState.firstVisibleItemScrollOffset
            selectionPause.onScrollSettled(movedOuter, isAtBottom)
            followBottom = if (movedOuter) isAtBottom else start?.following == true
        }
    }

    // 选字暂停跟随后只要离底就可主动恢复；正常跟随仍用半屏门槛避免逐帧闪烁。
    // messagesReady / messages.isEmpty() 与 totalItemsCount 是同一枚硬币的两面：layoutInfo 是
    // 「最后一次布局 pass」的产物，LazyColumn 卸载（空会话 WelcomeState、加载占位）后不会自动
    // 清空——旧会话翻历史后切到空会话，残留布局会让按钮悬在新会话上。totalItemsCount 再拦截
    // 「新列表尚未按当前消息重测」（layout 开始前 layoutInfo 仍是旧会话的）那一帧。
    val isFarFromBottom by remember(inputBarReservePx, messagesReady, messages.size, chatItems.size) {
        derivedStateOf {
            if (!messagesReady || messages.isEmpty()) return@derivedStateOf false
            if (!listState.canScrollForward) return@derivedStateOf false
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
                ?: return@derivedStateOf false
            if (layout.totalItemsCount != chatItems.size + 1) return@derivedStateOf false
            if (lastVisible.index < layout.totalItemsCount - 1) return@derivedStateOf true
            val safeBottom = layout.viewportEndOffset - inputBarReservePx
            (lastVisible.offset + lastVisible.size) - safeBottom > layout.viewportEndOffset / 2
        }
    }
    val toolGroupKeys = remember(chatItems) { chatItems.filter { it.toolGroup != null }.map { it.key } }
    LaunchedEffect(isFarFromBottom, toolGroupKeys) { toolFoldHoldBack.update(toolGroupKeys, isFarFromBottom) }
    // 同长度列表也可能换了会话。只找视口之前的用户消息，跳过持有同一消息的轮头折叠条。
    val prevUserItemIndex by remember(messagesReady, chatItems) {
        derivedStateOf {
            if (!messagesReady) return@derivedStateOf -1
            val end = listState.firstVisibleItemIndex.coerceIn(0, chatItems.size)
            for (index in end - 1 downTo 0) {
                val item = chatItems[index]
                if (item.message.role == MessageRole.USER && item.turnHeader == null) return@derivedStateOf index
            }
            -1
        }
    }

    HideKeyboardOnListDrag(listState, keyboardController, androidx.compose.ui.platform.LocalFocusManager.current)
    // 选字后由主动滚回底部恢复跟随，不以松手或菜单收起作为恢复信号。
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> followBottom = false
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    // 松手后延迟判定是否恢复跟随：等惯性滚动稳定，
                    // 避免「松手在底部但惯性上滑」被立即拉回。
                    scope.launch {
                        delay(150)
                        if (!userScrollGesture && selectionPause.canFollow(pointerDown)) followBottom = isAtBottom
                    }
                }
            }
        }
    }
    // 手指已抬起、惯性已停、且停在底部附近才重新开启跟随：拖动中途不动它，
    // 否则每回合上百次 pin 会把正在上翻的视口来回抖。
    LaunchedEffect(listState) {
        snapshotFlow {
            isAtBottom && !userScrollGesture && selectionPause.canFollow(pointerDown) && !nestedFling && !listState.isScrollInProgress
        }.collect { settledAtBottom ->
            if (settledAtBottom) followBottom = true
        }
    }

    // 贴底定位（发送消息、切换会话）：直接滚到锚点——scrollToItem 的目标 offset 使
    // 最后一项底部恰好停在悬浮层上方（contentPadding 预留 reserve，滚到该位置即列表
    // 可滚的最底部，无需依赖动画与逐步对齐）。
    val snapToBottom: suspend () -> Unit = {
        val lastIndex = listState.layoutInfo.totalItemsCount - 1
        if (lastIndex >= 0) {
            // 滚到列表可滚最底部：scrollToItem 的 offset 会被 clamp 到 maxScroll，
            // 最后一项底部恰好停在 contentPadding 底部（= 悬浮层上沿预留），无需手算项高度。
            listState.scrollToItem(lastIndex, Int.MAX_VALUE)
        }
    }

    // 只向下校准，避免异步重排来回拉扯。常驻闭包通过 State 取最新的留白和会话窗口。
    val reservePxState = rememberUpdatedState(inputBarReservePx)
    val deadbandPxState = rememberUpdatedState(deadbandPx)
    val busyState = rememberUpdatedState(isBusy)
    val calibrateToAnchor: suspend () -> Unit = remember(listState) {
        {
            if (!latestMessagesState.value.hasNewer && followBottom && selectionPause.canFollow(pointerDown) && !userScrollGesture && !nestedFling && listState.canScrollForward) {
                val layout = listState.layoutInfo
                val lastIndex = layout.totalItemsCount - 1
                if (lastIndex >= 0) {
                    val lastVisible = layout.visibleItemsInfo.lastOrNull()
                    val safeBottom = layout.viewportEndOffset - reservePxState.value
                    // 最后一项被推出视口下方（跟丢）：只能回锚点。
                    val lost = lastVisible == null || lastVisible.index < lastIndex
                    // 死区内的超出不动：流式重排的亚像素抖动不该每帧都计数。
                    val overshoot = if (lastVisible == null) 0f else
                        (lastVisible.offset + lastVisible.size - safeBottom).toFloat()
                    if (lost) {
                        listState.scrollToItem(lastIndex, Int.MAX_VALUE)
                    } else if (overshoot > deadbandPxState.value) {
                        // 按超出量平移而不是跳回固定锚点：位移与内容增长一一对应，视口不会来回抖。
                        listState.scrollBy(overshoot)
                    }
                }
            }
        }
    }

    // 事件驱动贴底校准：不再在 isBusy 期间 60/120Hz 空转 withFrameNanos，改为监听列表最后可见项的
    // (index, bottomEdge, totalItemsCount) 实际变化时才校准；收工后保留 1.2s 尾段监听，接住 md 异步重排。
    LaunchedEffect(listState, messagesReady) {
        if (!messagesReady) return@LaunchedEffect
        snapshotFlow { followBottom && !selectionPause.paused && (busyState.value || listState.isScrollInProgress) }
            .distinctUntilChanged()
            .collectLatest { active ->
                val layoutSignal = snapshotFlow {
                    val layout = listState.layoutInfo
                    val last = layout.visibleItemsInfo.lastOrNull()
                    Triple(last?.index ?: -1, (last?.offset ?: 0) + (last?.size ?: 0), layout.totalItemsCount)
                }.distinctUntilChanged()
                if (active) {
                    layoutSignal.collect { calibrateToAnchor() }
                } else {
                    // 收工那一刻内容未必已稳定（md 异步解析往往落在后面），继续监听一小段布局变化再收手。
                    withTimeoutOrNull(CALIBRATE_TAIL_MS) {
                        layoutSignal.collect { calibrateToAnchor() }
                    }
                }
            }
    }

    // 内容变化信号旁路：消息条数变化时立即校准一次（流式尾巴变化由 StreamingTailHost 回调触发）。
    val latestMessageCount = rememberUpdatedState(messages.size)
    LaunchedEffect(listState, messagesReady) {
        if (!messagesReady) return@LaunchedEffect
        snapshotFlow { latestMessageCount.value }
            .distinctUntilChanged()
            .collect { calibrateToAnchor() }
    }

    // 要发送的文本显式传入：语音回调里先写草稿再发，而草稿经 StateFlow 回灌到组合要等下一帧，
    // 此处再读 inputText 会拿到写之前的旧值，把刚识别出的语音弄丢。
    val sendMessage: (String) -> Unit = { rawText ->
        // 粘贴标记在这里还原成原文：模型与落库历史看到的都是完整内容，输入框只显示标记。
        val text = viewModel.expandPastes(rawText).trim()
        if (text.isNotEmpty() || pendingAttachments.isNotEmpty()) {
            val prepared = prepareAttachmentRequest(context, text, pendingAttachments)
            // 统一走队列：AI 忙时入队（等本轮结束后自动发送下一条），空闲时直接发送。
            viewModel.enqueueAgentRequest(
                request = text,
                modelRequest = prepared.modelRequest,
                currentFile = currentFile,
                selectedCode = selectedCode,
                projectRoot = projectRoot,
                inputImages = prepared.images,
                inputAttachments = prepared.attachments
            )
            if (messagesState.windowAnchorId != null || pendingScroll != null) {
                positionedSession = null
                viewModel.showLatestMessages()
            }
            viewModel.clearInputDraft(); viewModel.setPendingAttachments(emptyList())
            selectionPause.resume()
            followBottom = true
            scope.launch {
                kotlinx.coroutines.delay(0)
                snapToBottom()
            }
        }
    }

    // 切换会话 / 打开搜索命中：优先定位到目标消息，否则贴底并恢复跟随。
    LaunchedEffect(currentSessionId, messagesReady, pendingScroll, chatItems, messagesState.windowAnchorId) {
        if (!messagesReady) return@LaunchedEffect
        val pending = pendingScroll
        if (pending != null && pending.first == currentSessionId) {
            if (messagesState.windowAnchorId != pending.second) return@LaunchedEffect
            // 不能只按 message.id 找：超长正文被拆成 `${id}#chunk$idx` 多条 item。
            val index = findChatMessageIndex(chatItems, pending.second)
            if (index >= 0) {
                selectionPause.resume()
                withFrameNanos { }
                followBottom = false
                listState.scrollToItem(index)
                positionedSession = currentSessionId
                viewModel.consumePendingScroll()
            } else {
                // 目标在收起的整轮里：收起时不产出过程子项，先把那一轮展开，重组后下一帧再定位。
                // 展开态已记录仍找不到（消息可能已被删除）就放弃，避免卡在待定位态。
                val turnKey = turnKeys[pending.second]
                if (turnKey != null && viewModel.turnExpansionOverrides[turnKey] != true) {
                    viewModel.setTurnExpanded(turnKey, true)
                } else {
                    viewModel.consumePendingScroll()
                }
            }
            return@LaunchedEffect
        }
        if (positionedSession != currentSessionId && messagesState.windowAnchorId == null) {
            selectionPause.resume()
            withFrameNanos { }
            snapToBottom()
            positionedSession = currentSessionId
            followBottom = true
        }
    }

    // 展开工具卡只暂停跟随，主动重定位会使高于一屏的卡片跳到顶部。
    val onToolItemToggled: () -> Unit = { followBottom = false }

    // 只沿用户手势方向换页，避免定位后两端同时可见导致窗口来回跳。
    LaunchedEffect(listState, currentSessionId, messagesReady, pendingScroll) {
        pagingDirection = null
        if (!messagesReady || pendingScroll != null) return@LaunchedEffect
        snapshotFlow {
            val state = latestMessagesState.value
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: return@snapshotFlow null
            when (pagingDirection) {
                false -> false.takeIf { state.hasMore && listState.firstVisibleItemIndex <= 2 }
                true -> true.takeIf { state.hasNewer && last >= layout.totalItemsCount - 3 }
                null -> null
            }
        }.collect { newer ->
            if (newer != null) {
                pagingDirection = null
                viewModel.pageMessages(latestMessagesState.value, newer)
            }
        }
    }

    val executionMode = settingsViewModel?.executionMode?.collectAsStateWithLifecycle()?.value
    val connectionState = settingsViewModel?.connectionState?.collectAsStateWithLifecycle()?.value
    val isRemote = executionMode == com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH

    val markdownImageTransformer = remember(viewModel.fileAccess) {
        MarkdownImageTransformer(viewModel.fileAccess)
    }
    val imageViewerState = rememberImageViewerState()
    val viewerDecodeSpec = rememberViewerDecodeSpec()
    val chatImageLoad = remember(viewModel.fileAccess, viewerDecodeSpec) {
        chatImageLoader(viewModel.fileAccess, viewerDecodeSpec.maxEdge, viewerDecodeSpec.maxPixels)
    }

    // 附件点击：普通文件交给系统 app（远程模式要先下载），HTML 走应用内预览。
    val attachmentOpener = rememberAttachmentOpener(context, viewModel.fileAccess, scope)
    // 压缩摘要上的撤销入口：摘要条数变化（新压一次 / 撤掉一次）时重新判定还能不能撤。
    val summaryCount = remember(messages) { messages.count { it.isContextSummary } }
    val compactionRevert = rememberCompactionRevert(currentSessionId, summaryCount)

    // 过程项一律由 [flattenTurnProcesses] 平铺成主列表 item：折叠头与分组头在这里只画自己那一行，
    // 不再内联展开子项——展开就是列表里多出几个顶层 item，交给 LazyColumn 按可见范围组合。
    @Composable
    fun RenderChatItem(item: ChatRenderItem) {
        val header = item.turnHeader
        val group = item.toolGroup
        when {
            header != null -> TurnHeaderRow(
                running = header.running,
                startMs = item.message.timestamp,
                durationMs = header.endMessageId?.let { taskDurations[it] },
                outcome = item.turnOutcome,
                liveLabel = turnLiveLabel.takeIf { header.running },
                expanded = header.expanded,
                onToggle = {
                    viewModel.setTurnExpanded(header.key, !header.expanded)
                    onToolItemToggled()
                }
            )
            item.contentType == REASONING_CONTENT_TYPE -> {
                // 助手的思考抽为过程项：展开态交给宿主持久化，划出视口/切页返回仍保持。
                ReasoningBubble(
                    text = item.message.reasoning.orEmpty(),
                    cache = markdownCache,
                    durationMs = reasoningDurations[item.message.id],
                    expandedOverride = reasoningOverrideSnapshot[item.message.id],
                    onExpandedChange = { viewModel.setReasoningExpanded(item.message.id, it) }
                )
            }
            group != null -> {
                val groupRunning = group.any { it.id in runningToolIds || it.isToolRunning(null) }
                ToolCallGroupHeader(
                    count = group.size,
                    running = groupRunning,
                    expanded = item.groupExpanded,
                    onToggle = {
                        viewModel.setToolExpanded(item.key, !item.groupExpanded)
                        onToolItemToggled()
                    },
                    summary = toolGroupActivitySummary(group)
                )
            }
            item.subAgentGroup != null -> {
                val subAgents = item.subAgentGroup
                SubAgentGroupCard(
                    messages = subAgents,
                    isRunning = { m -> m.id in runningToolIds || m.isToolRunning(null) }
                )
            }
            else -> {
                val message = item.message
                val live = if (message.id in runningToolIds) liveToolOutput(viewModel, message.id) else null
                val variantGroup = message.variantGroupId
                val onVariantSelect: ((Int) -> Unit)? = variantGroup?.let { group ->
                    { position -> viewModel.selectMessageVariant(group, position) }
                }
                val onVariantDelete: (() -> Unit)? = variantGroup?.let { group ->
                    { viewModel.deleteMessageVariant(group, message.variantIndex) }
                }
                AgentMessageItem(
                    message = message,
                    showActions = message.id in actionableMessageIds,
                    liveOutput = live,
                    markdownCache = markdownCache,
                    contentSlice = item.slice,
                    isChunkHeader = item.isChunkHeader,
                    isChunkFooter = item.isChunkFooter,
                    variantPosition = message.variantIndex,
                    variantCount = message.variantCount,
                    compactionRevert = compactionRevert,
                    onVariantSelect = onVariantSelect,
                    onVariantDelete = onVariantDelete,
                    onReadAloud = { readAloudViewModel.toggle(it.content) },
                    isReadingAloud = readingText == message.content,
                    voiceMode = voiceMode,
                    isVoicePlaying = readingText == message.content,
                    onVoiceTogglePlay = {
                        readAloudViewModel.toggle(
                            message.content,
                            if (message.role == MessageRole.USER) VoiceSpeaker.USER else VoiceSpeaker.AI
                        )
                    },
                    showSoulHeader = item.showSoulHeader,
                    reasoningVisible = item.reasoningVisible,
                    contentPadding = if (item.groupMember) ToolGroupMemberPadding else PaddingValues(0.dp),
                    onRewindClick = { viewModel.openRewindMenu(it) },
                    onMoreClick = { messageForMenu = it },
                    toolExpandedOverride = toolGroupOverrideSnapshot[message.id],
                    onToolExpandedChange = { isExpanded -> viewModel.setToolExpanded(message.id, isExpanded) },
                    onToolToggle = onToolItemToggled,
                    reasoningDurationMs = reasoningDurations[message.id],
                    toolDurationMs = toolDurations[message.id],
                    // 消息自带的思考块（不是抽出来的过程项）也要跟宿主持久化：展开态按消息 id 存。
                    reasoningExpandedOverride = reasoningOverrideSnapshot[message.id],
                    onReasoningExpandedChange = { viewModel.setReasoningExpanded(message.id, it) },
                    taskDurationMs = taskDurations[message.id],
                    turnUsage = turnUsages[message.id],
                    entryDelayMs = messageEntryDelays[message.id]
                )
            }
        }
    }

    CompositionLocalProvider(
        LocalMessageSelectionPause provides selectionPause,
        LocalMarkdownImageTransformer provides markdownImageTransformer,
        LocalImageViewer provides imageViewerState,
        LocalAttachmentOpener provides attachmentOpener,
        LocalSubAgentCardBridge provides viewModel.subAgentCardBridge,
        LocalInlineTagRegistry provides inlineTagRegistry
    ) {
        Scaffold(
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            ChatHeader(
                inputTokens = sessionInputTokens,
                outputTokens = sessionOutputTokens,
                sessionId = currentSessionId,
                onOpenDrawer = {
                    keyboardController?.hide()
                    onOpenDrawer()
                },
                onNewChat = { viewModel.newSession() },
                onNavigateToTerminal = onNavigateToTerminal,
                onNavigateToGit = onNavigateToGit,
                onNavigateToBrowser = onNavigateToBrowser,
                onNavigateToShared = onNavigateToShared,
                currentMode = currentMode,
                onToggleMode = { viewModel.setSessionMode(it) },
                voiceMode = voiceMode,
                onToggleVoiceMode = { readAloudViewModel.setChatVoiceMode(!voiceMode) },
                connectionState = connectionState?.takeIf { isRemote },
                showMenuButton = showMenuButton,
                terminalActive = terminalActive,
                gitActive = gitActive,
                browserActive = browserActive,
                pluginEntries = pluginHost?.slots?.header.orEmpty(),
                pluginLanguageTag = pluginHost?.languageTag ?: "zh-CN",
                onPluginEntry = { pluginHost?.open(it) }
            )
        }
    ) { padding ->
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(padding)
        ) {
        // 大屏正文列限宽居中：铺满整个平板宽度会让一行文字过长、气泡横跨全屏，读起来很累。
        // 窄窗下 readableContentMaxWidth() 返回 Dp.Unspecified，widthIn 不产生任何约束。
        // 键盘弹出时窗口会 resize（manifest 是 adjustResize）。悬浮层必须知道自己最多能占多高，
        // 否则「提问面板（上限 480dp）+ 输入框 + 横幅」会顶出可视区、顶部被裁——用户看到的就是
        // 点输入框后整页被顶上去。
        BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .widthIn(max = readableContentMaxWidth())
                .fillMaxSize()
        ) {
            val floatingLayerMaxHeight = maxHeight
            val appearance = LocalChatAppearance.current
            val messageDensity = chatMessageDensity(appearance.fontScalePercent)
            // 分屏时按消息列的实际宽度判断，大字下优先给正文让出空间。
            val messageInset = when {
                appearance.compactMessages -> Spacing.sm
                windowWidthClassOf((maxWidth.value / messageDensity.fontScale).toInt()) == WindowWidthClass.COMPACT -> Spacing.md
                else -> Spacing.lg
            }
            // 内容层：消息列表延伸到屏幕底部，输入框悬浮其上，滚动时卡片可滑入输入框后面
            Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f)) {
                if (!messagesReady) {
                    // 远程模式连接未就绪时显示连接状态占位，避免空白或旧工作区记录闪烁
                    if (isRemote && connectionState != null && connectionState != com.aharou.feature.agent.domain.container.ConnectionState.CONNECTED) {
                        RemoteConnectingPlaceholder(state = connectionState)
                    } else if (showMessagesLoading) {
                        com.aharou.core.ui.LoadingSkeleton(Modifier.fillMaxSize().padding(horizontal = messageInset), chat = true)
                    }
                } else if (messages.isEmpty()) {
                    WelcomeState(
                        bottomReserve = with(LocalDensity.current) { inputBarReservePx.toDp() },
                        modifier = Modifier.fillMaxSize()
                    )
                } else CompositionLocalProvider(LocalDensity provides messageDensity) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize()
                            .nestedScroll(userScrollConnection)
                            .pointerInput(listState) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    pointerDown = true
                                    try {
                                        do {
                                            val event = awaitPointerEvent(PointerEventPass.Final)
                                        } while (event.changes.any { it.pressed })
                                    } finally {
                                        pointerDown = false
                                    }
                                }
                            },
                        contentPadding = PaddingValues(
                            start = messageInset, end = messageInset,
                            top = if (appearance.compactMessages) Spacing.sm else Spacing.md,
                            bottom = with(messageDensity) { inputBarReservePx.toDp() }
                        )
                    ) {
                        itemsIndexed(chatItems, key = { _, it -> it.key }, contentType = { _, it -> it.contentType }) { _, item ->
                            RenderChatItem(item)
                        }
                        // 尾巴 item 下沉到 StreamingTailHost：高频流式 StateFlow 只重组该 item 内部，不波及整个 AIChatPanel。
                        item(key = "__active__", contentType = "tail") {
                            if (messagesState.hasNewer) {
                                TextButton(onClick = { viewModel.pageMessages(messagesState, true) }) {
                                    Text(stringResource(R.string.operit_market_load_more))
                                }
                                return@item
                            }
                            StreamingTailHost(
                                viewModel = viewModel,
                                activeToolName = activeToolName,
                                currentSessionId = currentSessionId,
                                messages = messages,
                                isBusy = isBusy,
                                pendingPermissionActive = pendingPermission != null,
                                pendingQuestionActive = pendingQuestion != null,
                                markdownCache = markdownCache,
                                reasoningExpandedOverride = reasoningOverrideSnapshot[streamingReasoningKey],
                                onReasoningExpandedChange = { viewModel.setReasoningExpanded(streamingReasoningKey, it) },
                                onStreamingContentChanged = { scope.launch { calibrateToAnchor() } },
                            )
                        }
                    }
                }
            }
            } // 内容层结束

            // 悬浮层：错误气泡 / 面板 / 输入框（蒙版在 ChatInputBar 内部，跟随键盘上移）
            val floatingPanelAlpha by animateFloatAsState(
                targetValue = if (listState.isScrollInProgress) 0.4f else 1f,
                animationSpec = tween(200),
                label = "floating-panel-alpha"
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    // 高度封顶在可用高度内：内部 weight 才会真正生效，提问面板按剩余空间收缩（它自己已有 verticalScroll），而不是把顶部顶到屏幕外。
                    .heightIn(max = floatingLayerMaxHeight)
                    // 实测悬浮层实际高度作为滚动留白，横幅/面板/输入框任何形态都不遮挡最后一条
                    .onGloballyPositioned { if (it.size.height > 0) floatingLayerHeightPx = it.size.height }
            ) {
            ChatRecoveryNotices(viewModel)
            Box(modifier = Modifier.fillMaxWidth().graphicsLayer { alpha = floatingPanelAlpha }) {
                StatusBanner(state = agentState, onRetry = { viewModel.retryLastFailedRequest() })
            }

            // 退场动画期间 uploadingCount 已归零，直接读会淡出一个「正在上传 0 个文件」，
            // 与 StatusBanner 同样用非空记忆值兜住退场。
            val lastUploadingCount = rememberLastNonNull(uploadingCount.takeIf { it > 0 })
            AnimatedVisibility(
                visible = uploadingCount > 0,
                modifier = Modifier.graphicsLayer { alpha = floatingPanelAlpha },
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                lastUploadingCount?.let { UploadingBanner(count = it) }
            }

            val questionForPanel = rememberLastNonNull(pendingQuestion)
            AnimatedVisibility(
                visible = pendingQuestion != null,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .graphicsLayer { alpha = floatingPanelAlpha },
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                questionForPanel?.let { question ->
                    AskUserQuestionPanel(
                        question = question,
                        onConfirm = { answer -> viewModel.resolveUserQuestion(question.id, answer) },
                        onSkip = { viewModel.resolveUserQuestion(question.id, UserQuestionAnswer(emptyList())) },
                        forceCollapse = dashboardCollapseActive
                    )
                }
            }

            val planApproval by viewModel.pendingPlanApproval.collectAsStateWithLifecycle()
            val planApprovalTitle by viewModel.pendingPlanApprovalSessionTitle.collectAsStateWithLifecycle()
            val planForPanel = rememberLastNonNull(planApproval)
            AnimatedVisibility(
                visible = planApproval != null,
                modifier = Modifier.graphicsLayer { alpha = floatingPanelAlpha },
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                planForPanel?.let { state ->
                    PlanApprovalPanel(
                        state = state,
                        onApprove = { viewModel.approvePlanAndBuild(it) },
                        onRefine = { viewModel.refinePlan(it) },
                        forceCollapse = dashboardCollapseActive,
                        sessionTitle = planApprovalTitle
                    )
                }
            }

            // [Aharou] 小屏幕：底部浮动工具条（本轮有工具调用时保留可见并支持一键收起）
            FloatingToolScreenHost(
                viewModel = viewModel,
                currentSessionId = currentSessionId,
                messages = if (messagesReady) messages else emptyList(),
                onOpenDetail = { id -> ToolComputerSignal.request(id) },
                onStop = { viewModel.stopAgent() },
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 6.dp),
            )

            FileMentionMenu(
                state = fileMentionState, busy = isBusy,
                onSelect = { viewModel.applyFileMention(it) }
            )
            MusicChatPlayer()
            DashboardInputsProvider(
                inputs = dashboardInputs,
                onInputChange = { id, text -> dashboardInputs = dashboardInputs + (id to text) }
            ) {
                ChatInputBar(
                    pluginContext = if (sessionReady && currentSessionId != null) ({ buildDashboardContext().copy(inputs = emptyMap()) }) else null,
                    value = inputText,
                    onValueChange = viewModel::updateInputDraft,
                    onSend = { text -> sendMessage(text) },
                    enterToSend = settingsViewModel?.enterToSend?.collectAsStateWithLifecycle()?.value ?: false,
                    onStop = { viewModel.stopAgent() },
                    onForceStop = { viewModel.forceStopAgent() },
                    isBusy = isBusy,
                    canForceStop = currentSessionId?.let { it in activeAgentSessions } == true,
                    onOpenDashboardUrl = { url ->
                        // 自定义面板里的链接走内置浏览器：先建/选中标签页再跳过去。
                        viewModel.browserTabPool.selectOrCreateTabForURL(url)
                        onNavigateToBrowser()
                    },
                    activeProvider = activeProvider,
                    providers = providers,
                    modelMetadata = modelMetadata,
                    onSelectModel = { p, m ->
                        viewModel.setSessionProviderModel(p, m)
                    },
                    currentMode = currentMode,
                    onToggleMode = { viewModel.setSessionMode(it) },
                    reasoningEffort = reasoningEffort,
                    onReasoningEffortChange = { viewModel.setSessionReasoningEffort(it) },
                    fastMode = fastMode,
                    onFastModeChange = { viewModel.setSessionFastMode(it) },
                    pendingAttachments = pendingAttachments,
                    onRemoveAttachment = ::removePendingAttachment,
                    onReadAttachment = { path -> viewModel.readAttachmentText(path) },
                    pastedTexts = pastedTexts,
                    onStashPaste = { viewModel.stashPastedText(it) },
                    onRemovePaste = { viewModel.removePastedText(it) },
                    canUploadFiles = canUploadFiles,
                    canUploadImages = canUploadImages,
                    onUploadFile = { filePicker.launch(arrayOf("*/*")) },
                    onUploadImage = {
                        imagePicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onTakePhoto = takePhoto,
                    slashCommands = slashCommands,
                    queuedRequests = queuedRequests,
                    onRemoveQueued = { viewModel.removeQueuedRequest(it) },
                    onMoveQueued = { from, to -> viewModel.moveQueuedRequest(from, to) },
                    onEditQueued = { queuedEditing = it },
                    onInterjectQueued = { viewModel.interjectQueuedRequest(it) },
                    dashboardState = currentDashboardState,
                    todoItems = currentTodoItems,
                    sessionId = currentSessionId.orEmpty(),
                    onTodoExpandedChange = { todoExpanded = it },
                    // 键盘弹出不再强制收起：面板自己会在展开前先收键盘（不然点了没反应）。
                    // 这里只保留弹窗/提问/审批这类遮罩场景的强制收起。
                    forceCollapseDashboard = pendingPermission != null || pendingQuestion != null || planApproval != null,
                    onDashboardExpandedChange = { dashboardExpanded = it },
                    onRefreshDashboard = {
                        activeProvider?.let {
                            val context = buildDashboardContext(refreshReason = "manual")
                            settingsViewModel?.refreshProviderDashboard(it, context = context, force = true)
                        }
                    },
                    onRefreshDashboardByButton = { buttonTitle, buttonValue ->
                        activeProvider?.let {
                            val context = buildDashboardContext(
                                refreshReason = "button",
                                buttonTitle = buttonTitle,
                                buttonValue = buttonValue.orEmpty()
                            )
                            settingsViewModel?.refreshProviderDashboard(it, context = context, force = true)
                        }
                    },
                    tokenEstimated = contextUsages[currentSessionId]?.estimated ?: (sessionLastInputTokens <= 0 && currentSessionId != null),
                    tokenProgress = run {
                        val contextLimit = activeModelMetadata?.let {
                            com.aharou.feature.settings.domain.model.ModelContextPolicy.effectiveInputBudget(it)
                        } ?: 0
                        val usage = contextUsages[currentSessionId]?.takeIf { sessionLastInputTokens > 0 || isBusy }
                        if (contextLimit > 0) {
                            (usage?.inputTokens ?: sessionLastInputTokens).toFloat() / contextLimit
                        } else 0f
                    },
                    isScrolling = listState.isScrollInProgress,
                    forceOpenModelSheet = onboardingStep == OnboardingStep.SIMULATE_CHOOSE_MODEL,
                    onSelectModelInOnboarding = onSelectModelInOnboarding,
                    onModelSheetDismiss = onDismissModelSheetInOnboarding,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onboardingTarget(OnboardingStep.SEND_MESSAGE)
                )
            }
            } // 悬浮层结束

            // 悬浮授权弹窗：独立于底栏排版流，悬浮于输入框上方，避免撑大底栏高度导致消息列表被顶上去。
            // 用户上下滑动消息列表时跟随透明弱化，不遮挡阅读视线。
            val permissionForPanel = rememberLastNonNull(pendingPermission)
            val batchForPanel = rememberLastNonNull(pendingBatch)
            val anyPermissionPending = pendingPermission != null || pendingBatch != null
            var permissionPanelHeightPx by remember { mutableStateOf(0) }
            AnimatedVisibility(
                visible = anyPermissionPending,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = with(LocalDensity.current) { floatingLayerHeightPx.toDp() } + Spacing.xs)
                    .onGloballyPositioned { permissionPanelHeightPx = if (anyPermissionPending) it.size.height else 0 },
                enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 3 } + scaleIn(initialScale = 0.96f, animationSpec = tween(220)),
                exit = fadeOut(tween(160)) + slideOutVertically(tween(160)) { it / 3 } + scaleOut(targetScale = 0.96f, animationSpec = tween(160))
            ) {
                PermissionOverlayContent(
                    batch = batchForPanel,
                    request = permissionForPanel,
                    sessionTitle = pendingPermissionSessionTitle,
                    forceCollapse = dashboardCollapseActive,
                    isScrolling = listState.isScrollInProgress,
                    onBatchChoice = { choice -> batchForPanel?.let { viewModel.resolveToolPermissionBatch(it.id, choice) } },
                    onRequestChoice = { choice -> permissionForPanel?.let { viewModel.resolveToolPermission(it.id, choice) } }
                )
            }

            val permissionOffsetPx = with(LocalDensity.current) {
                if (anyPermissionPending) permissionPanelHeightPx + Spacing.xs.toPx() else 0f
            }

            // 滚到上一条用户消息：与回底按钮同位于输入框右上角上方，堆在它正上方一档。
            // 只有上方确实还有我发的消息时才出现（不看滚动方向，与回底按钮同思路）。
            // 点击先停跟随，否则校准循环下一帧就把视口拉回底部，看不出跳转。
            androidx.compose.animation.AnimatedVisibility(
                visible = prevUserItemIndex >= 0,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = Spacing.lg)
                    .padding(bottom = with(LocalDensity.current) {
                        (floatingLayerHeightPx + permissionOffsetPx + FLOATING_LAYER_GAP_DP.toPx()).toDp() +
                            SCROLL_BUTTON_SIZE_DP.dp + Spacing.sm
                    })
                    .graphicsLayer { alpha = if (listState.isScrollInProgress) 0.4f else 1f },
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut()
            ) {
                ScrollToPrevUserButton(
                    onClick = {
                        followBottom = false
                        // 下标在点击后重算：launch 里的代码要等到下一帧才跑，那一刻列表可能已经变了
                        // （新消息、压缩、切会话），原值会变成 -1，而 animateScrollToItem 对负下标直接抛。
                        val target = prevUserItemIndex
                        scope.launch { if (target >= 0) listState.animateScrollToItem(target) }
                    }
                )
            }

            // 滚动到底部按钮：悬浮在输入框右上角上方（避让底栏及可能悬浮的授权弹窗），离底超过半屏时
            // 显示，不看滚动方向——往上翻历史后停住恰恰是最需要一键回底的时刻；滚动时跟随输入框淡出。
            androidx.compose.animation.AnimatedVisibility(
                visible = (messagesReady && messagesState.hasNewer) || isFarFromBottom || (selectionPause.paused && messagesReady && messages.isNotEmpty() && !isAtBottom),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = Spacing.lg)
                    .padding(bottom = with(LocalDensity.current) { (floatingLayerHeightPx + permissionOffsetPx + FLOATING_LAYER_GAP_DP.toPx()).toDp() })
                    .graphicsLayer { alpha = if (listState.isScrollInProgress) 0.4f else 1f },
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut()
            ) {
                ScrollToBottomButton(
                    onClick = {
                        selectionPause.resume()
                        followBottom = true
                        if (messagesState.windowAnchorId != null) {
                            positionedSession = null
                            viewModel.showLatestMessages()
                        } else scope.launch { snapToBottom() }
                    }
                )
            }

            val rewindPreviewFiles by viewModel.rewindPreviewFiles.collectAsStateWithLifecycle()
            val rewindUndoRecords by viewModel.rewindUndoRecords.collectAsStateWithLifecycle()
            var showUndoTimeline by remember { mutableStateOf(false) }
            // 涉及代码还原的选项先过一道确认：回退点对应哪一天、会动到几个文件，都得先看清楚。
            var pendingCodeRewind by remember { mutableStateOf<RewindOption?>(null) }

            targetRewindMessageId?.let { targetId ->
                val targetMsg = messages.find { it.id == targetId }
                RewindOptionsBottomSheet(
                    promptSnippet = targetMsg?.content ?: "",
                    undoRecordCount = rewindUndoRecords.size, checkpointId = targetId, loadDiff = { viewModel.previewRewindDiff(it) },
                    onShowTimeline = { showUndoTimeline = true },
                    onOptionSelected = { option ->
                        if (option == RewindOption.RESTORE_CODE || option == RewindOption.RESTORE_CODE_AND_CONVERSATION) {
                            pendingCodeRewind = option
                        } else {
                            viewModel.executeRewindOption(targetId, option) { text, attachments ->
                                viewModel.updateInputDraft(text)
                                scope.launch { viewModel.setPendingAttachments(withContext(Dispatchers.IO) { attachments.map { it.toPendingAttachment() } }) } // 附件要解码图片 + 重编码 + base64，不能压主线程
                            }
                        }
                    },
                    onDismissRequest = { viewModel.dismissRewindMenu() }
                )
            }

            pendingCodeRewind?.let { option ->
                AlertDialog(
                    onDismissRequest = { pendingCodeRewind = null },
                    title = { Text(stringResource(R.string.checkpoint_confirm_rewind_title)) },
                    text = {
                        val targetTime = targetRewindMessageId
                            ?.let { id -> messages.find { it.id == id }?.timestamp }
                            ?: 0L
                        Text(
                            stringResource(
                                R.string.checkpoint_confirm_rewind_body,
                                formatRewindTime(targetTime),
                                rewindPreviewFiles
                            )
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val targetId = targetRewindMessageId
                            pendingCodeRewind = null
                            if (targetId != null) {
                                viewModel.executeRewindOption(targetId, option) { text, attachments ->
                                    viewModel.updateInputDraft(text)
                                    scope.launch { viewModel.setPendingAttachments(withContext(Dispatchers.IO) { attachments.map { it.toPendingAttachment() } }) }
                                }
                            }
                        }) { Text(stringResource(R.string.checkpoint_confirm_rewind_action)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingCodeRewind = null }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }

            if (showUndoTimeline) {
                AlertDialog(
                    onDismissRequest = { showUndoTimeline = false },
                    title = { Text(stringResource(R.string.checkpoint_undo_timeline_title)) },
                    text = {
                        if (rewindUndoRecords.isEmpty()) {
                            Text(stringResource(R.string.checkpoint_undo_timeline_empty))
                        } else {
                            Column(
                                modifier = Modifier
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                rewindUndoRecords.forEach { record ->
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                showUndoTimeline = false
                                                viewModel.undoRewind(record.id)
                                            }
                                            .padding(vertical = Spacing.sm)
                                    ) {
                                        Text(
                                            text = formatRewindTime(record.createdAt),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.checkpoint_undo_timeline_item,
                                                record.fileCount
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showUndoTimeline = false }) {
                            Text(stringResource(R.string.common_cancel))
                        }
                    }
                )
            }

            val rewindConflicts by viewModel.rewindConflicts.collectAsStateWithLifecycle()
            if (rewindConflicts.isNotEmpty()) {
                AlertDialog(
                    onDismissRequest = { viewModel.dismissRewindConflicts() },
                    title = { Text(stringResource(R.string.checkpoint_conflict_title)) },
                    text = {
                        Text(
                            stringResource(R.string.checkpoint_conflict_message, rewindConflicts.size) +
                                "\n" + rewindConflicts.joinToString("\n")
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { viewModel.dismissRewindConflicts() }) {
                            Text(stringResource(R.string.common_ok))
                        }
                    }
                )
            }

            messageForMenu?.let { message ->
                val clipboard = LocalClipboard.current
                val copyScope = rememberCoroutineScope()
                MessageActionsBottomSheet(
                    message = message,
                    onDismiss = { messageForMenu = null },
                    onEditClick = { editingMessage = message },
                    onRegenerateClick = { viewModel.regenerateMessage(message.id) },
                    onForkClick = { viewModel.forkSessionFromMessage(message.id) },
                    onCopyClick = {
                        copyScope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("message", message.content))) }
                    },
                    onDeleteClick = { viewModel.deleteMessage(message.id) }
                )
            }

            editingMessage?.let { message ->
                EditMessageDialog(
                    initialText = message.content,
                    onDismiss = { editingMessage = null },
                    onConfirm = { newContent ->
                        viewModel.updateMessageContent(message.id, newContent)
                        editingMessage = null
                    }
                )
            }

            queuedEditing?.let { req ->
                EditMessageDialog(
                    initialText = req.request,
                    onDismiss = { queuedEditing = null },
                    onConfirm = { newContent ->
                        viewModel.updateQueuedRequest(req.id, newContent)
                        queuedEditing = null
                    }
                )
            }
        }
        }
    }

        // Dialog 独立 window，挂 Scaffold 之后可覆盖整屏；平板双栏下也盖住聊天列，不被全局水印压住。
        ImageViewerHost(state = imageViewerState, load = chatImageLoad)
        ArtifactPreviewStateHost() // 产物预览（HTML/SVG）：全屏宿主挂主窗口，避开独立 sheet 窗口的 WebView 合成问题
    }
}


