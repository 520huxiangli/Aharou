package com.aharou.feature.terminal.presentation.component

import android.content.Context
import android.graphics.Typeface
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Brush
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.rememberImeBottomInset
import com.aharou.feature.agent.domain.container.ContainerInitState
import com.aharou.feature.terminal.data.repository.TerminalSettings
import com.aharou.feature.terminal.domain.RemoteTerminalSessionManager
import com.aharou.feature.terminal.domain.RunState
import com.aharou.feature.terminal.domain.TerminalTab
import com.aharou.feature.terminal.domain.font.TerminalFontManager
import com.aharou.feature.terminal.presentation.TerminalViewModel
import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import compose.icons.FeatherIcons
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Search
import compose.icons.feathericons.Settings
import compose.icons.feathericons.X
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

// ── 原版 风格终端配色（chrome 层；画布配色仍由主题预设控制）──
private val TerminalBg = Color(0xFF000000)
private val TerminalFg = Color(0xFFD4D4D4)
private val TerminalGreen = Color(0xFF34C759)
private val AccentBlue = Color(0xFF007AFF)
private val TopButtonBg = Color(0xFF2C2C2E)
private val AccessoryBg = Color(0xFF1F1F1F)
private val AccButtonBg = Color(0xFF404040)

/** chrome 文本统一走 JetBrains Mono（fusion 内置字体，与画布同族）。 */
private val TerminalMono = FontFamily(Font(R.font.jetbrains_mono_nl))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    viewModel: TerminalViewModel,
    onNavigateBack: () -> Unit,
    embedded: Boolean = false,
    /** [Aharou] 打开时预填到提示符的命令（来自聊天工具消息的“在终端中运行”）。 */
    initCommand: String? = null,
    /** [Aharou] initCommand 已预填后的回调（宿主清空，避免重复预填）。 */
    onInitCommandConsumed: () -> Unit = {},
) {
    val prepareState by viewModel.prepareState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val containerInit by viewModel.containerInit.collectAsStateWithLifecycle()
    val tabError by viewModel.tabError.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val terminalSettings by viewModel.terminalSettings.collectAsStateWithLifecycle()
    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val activeTabId by viewModel.activeTabId.collectAsStateWithLifecycle()
    val currentWorkspacePath by viewModel.currentWorkspacePath.collectAsStateWithLifecycle()
    val currentWorkspaceName by viewModel.currentWorkspaceName.collectAsStateWithLifecycle()
    var showToolsSheet by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }

    val activeTab = tabs.firstOrNull { it.id == activeTabId }
    val activeWorkspaceLabel = workspaceDisplayName(activeTab?.workspacePath)
        .ifBlank { currentWorkspaceName.ifBlank { workspaceDisplayName(currentWorkspacePath) } }

    // [Aharou] 从聊天工具消息「在终端中运行」进入时：命令预填到提示符（不自动回车，供过目）。
    LaunchedEffect(initCommand, prepareState) {
        if (initCommand.isNullOrBlank()) return@LaunchedEffect
        if (prepareState !is TerminalViewModel.PrepareState.Ready) return@LaunchedEffect
        delay(500)
        viewModel.write(initCommand)
        onInitCommandConsumed()
    }

    // 新建标签失败：以前只落日志，界面只看得到转圈结束；现在直接把原因弹出来。
    LaunchedEffect(tabError) {
        val message = tabError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearTabError()
    }

    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val imeHeightDp = with(density) { WindowInsets.ime.getBottom(density).toDp() }
    val imeVisible = imeHeightDp.value > 0f
    val compactForIme = shouldCollapseTerminalChrome(configuration.screenHeightDp, imeHeightDp.value)

    Scaffold(
        containerColor = TerminalBg,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (!compactForIme) {
                TerminalTopBar(
                    embedded = embedded,
                    workspaceName = activeWorkspaceLabel,
                    searchActive = showSearchBar,
                    onClose = onNavigateBack,
                    onToggleSearch = { showSearchBar = !showSearchBar },
                    onClear = { viewModel.writeBytes(0x0C) },
                    onTools = { showToolsSheet = true },
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(bottom = rememberImeBottomInset())
        ) {
            when (val state = prepareState) {
                is TerminalViewModel.PrepareState.Loading -> StatusView(
                    loading = true,
                    message = containerInitMessage(context, containerInit)
                )

                is TerminalViewModel.PrepareState.Error -> StatusView(
                    loading = false,
                    message = stringResource(R.string.terminal_start_failed, state.message),
                    actionLabel = stringResource(R.string.terminal_retry),
                    onAction = { viewModel.prepare() }
                )

                is TerminalViewModel.PrepareState.Ready -> TerminalReadyContent(
                    viewModel = viewModel,
                    compactForIme = compactForIme,
                    imeVisible = imeVisible,
                    terminalSettings = terminalSettings,
                    currentWorkspacePath = currentWorkspacePath,
                    currentWorkspaceName = currentWorkspaceName,
                    showSearchBar = showSearchBar,
                    onCloseSearch = { showSearchBar = false },
                )
            }
        }

        if (showToolsSheet) {
            TerminalSettingsSheet(
                settings = terminalSettings,
                onDismiss = { showToolsSheet = false },
                onSelectTheme = { viewModel.setTheme(it) },
                onChangeFontSize = { viewModel.setFontSize(it) },
                onChangeCursorStyle = { viewModel.setCursorStyle(it) },
                onChangeFontPath = { viewModel.setFontPath(it) }
            )
        }
    }
}

/**
 * 就绪后的终端主体。
 *
 * 单独拆成 Composable 而不是写在 Scaffold 的 content lambda 里：那个 lambda 已捕获大量状态，
 * 再叠 5 个委托会让 JVM 后端在 release 优化下内联 Column 失败
 *（Couldn't inline method call，仅 armsolo/x86solo release 复现）。
 */
@Composable
private fun ColumnScope.TerminalReadyContent(
    viewModel: TerminalViewModel,
    compactForIme: Boolean,
    imeVisible: Boolean,
    terminalSettings: TerminalSettings,
    currentWorkspacePath: String,
    currentWorkspaceName: String,
    showSearchBar: Boolean,
    onCloseSearch: () -> Unit,
) {
    val tabs by viewModel.tabs.collectAsStateWithLifecycle()
    val activeTabId by viewModel.activeTabId.collectAsStateWithLifecycle()
    val revision by viewModel.revision.collectAsStateWithLifecycle()
    val creatingTab by viewModel.creatingTab.collectAsStateWithLifecycle()
    @Suppress("UNUSED_EXPRESSION") revision

    var renamingTab by remember { mutableStateOf<TerminalTab?>(null) }
    var closingRunningTab by remember { mutableStateOf<TerminalTab?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var searchMatchIndex by remember { mutableIntStateOf(0) }

    val active = tabs.firstOrNull { it.id == activeTabId }
    val normalizedCurrentWs = currentWorkspacePath.trimEnd('/')
    val normalizedActiveWs = active?.workspacePath?.trimEnd('/').orEmpty()
    val workspaceMismatch = active != null &&
        normalizedActiveWs.isNotEmpty() &&
        normalizedCurrentWs.isNotEmpty() &&
        normalizedActiveWs != normalizedCurrentWs

    // 日志搜索结果：按活动标签 + 查询词 + 输出版本计算命中行号与文本。
    val searchMatches = remember(showSearchBar, searchQuery, active?.id, revision) {
        if (!showSearchBar || searchQuery.isBlank() || active == null) {
            emptyList()
        } else {
            val output = viewModel.readTabOutput(active.id)
            val lines = output.lines()
            lines.mapIndexedNotNull { index, line ->
                if (line.contains(searchQuery, ignoreCase = true)) {
                    SearchMatch(lineIndex = index, totalLines = lines.size, lineText = line)
                } else {
                    null
                }
            }
        }
    }

    LaunchedEffect(searchMatches.size, active?.id, searchQuery) {
        searchMatchIndex = if (searchMatches.isEmpty()) 0 else (searchMatches.size - 1)
    }

    fun jumpToMatch(index: Int) {
        val match = searchMatches.getOrNull(index) ?: return
        val view = active?.view ?: return
        val emulator = active.session.emulator ?: return
        match.showIn(view, emulator.mRows, emulator.screen.activeTranscriptRows)
    }

    LaunchedEffect(searchMatchIndex, searchMatches) {
        if (showSearchBar && searchMatches.isNotEmpty()) {
            jumpToMatch(searchMatchIndex)
        }
    }

    if (!compactForIme) {
        TabBar(
            tabs = tabs,
            activeTabId = activeTabId,
            currentWorkspacePath = normalizedCurrentWs,
            creating = creatingTab,
            onSelect = { viewModel.activate(it) },
            onLongPress = { renamingTab = it },
            onClose = { tab ->
                if (tab.runState is RunState.Running) {
                    closingRunningTab = tab
                } else {
                    viewModel.closeTab(tab.id)
                }
            },
            onNew = { viewModel.newTab() }
        )
    }

    if (!compactForIme && workspaceMismatch) {
        WorkspaceMismatchBanner(
            tabWorkspaceName = workspaceDisplayName(normalizedActiveWs),
            currentWorkspaceName = currentWorkspaceName.ifBlank { workspaceDisplayName(normalizedCurrentWs) },
            creating = creatingTab,
            onOpenInCurrentWorkspace = { viewModel.newTab() },
            accentColor = AccentBlue,
            fgColor = TerminalFg,
            bgColor = AccessoryBg,
            monoFont = TerminalMono
        )
    }

    if (showSearchBar && active != null) {
        TerminalLogSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            matchLines = searchMatches.map { it.lineText },
            currentIndex = searchMatchIndex.coerceIn(0, (searchMatches.size - 1).coerceAtLeast(0)),
            onPrev = {
                if (searchMatches.isNotEmpty()) {
                    searchMatchIndex = (searchMatchIndex - 1 + searchMatches.size) % searchMatches.size
                }
            },
            onNext = {
                if (searchMatches.isNotEmpty()) {
                    searchMatchIndex = (searchMatchIndex + 1) % searchMatches.size
                }
            },
            onClose = {
                searchQuery = ""
                onCloseSearch()
            },
            fgColor = TerminalFg,
            accentColor = AccentBlue,
            bgColor = AccessoryBg,
            monoFont = TerminalMono
        )
    }

    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        if (active == null) {
            StatusView(
                loading = creatingTab,
                message = stringResource(R.string.terminal_no_open_tabs),
                actionLabel = stringResource(R.string.common_new_tab),
                onAction = { viewModel.newTab() }
            )
        } else {
            key(active.id) {
                TerminalSurface(
                    tab = active,
                    viewModel = viewModel,
                    settings = terminalSettings
                )
            }
        }
    }

    if (activeTabId != null) {
        KeyboardAccessoryBar(
            viewModel = viewModel,
            tabs = tabs,
            activeTabId = activeTabId,
            imeVisible = imeVisible,
            accessoryBg = AccessoryBg,
            accButtonBg = AccButtonBg,
            accentBlue = AccentBlue,
            terminalGreen = TerminalGreen,
            monoFont = TerminalMono,
        )
    }

    renamingTab?.let { target ->
        RenameTabDialog(
            initialTitle = target.title,
            onDismiss = { renamingTab = null },
            onConfirm = { newTitle ->
                viewModel.renameTab(target.id, newTitle)
                renamingTab = null
            }
        )
    }

    closingRunningTab?.let { target ->
        CloseRunningTabDialog(
            tabTitle = target.title,
            onDismiss = { closingRunningTab = null },
            onConfirm = {
                viewModel.closeTab(target.id)
                closingRunningTab = null
            }
        )
    }
}

internal data class SearchMatch(
    val lineIndex: Int,
    val totalLines: Int,
    val lineText: String
) {
    fun showIn(view: TerminalView, visibleRows: Int, historyRows: Int) {
        val linesFromBottom = (totalLines - 1 - lineIndex).coerceAtLeast(0)
        view.topRow = -(linesFromBottom - visibleRows / 2).coerceIn(0, historyRows)
        // onScreenUpdated 会把未选中文本的视口拉回底部，搜索只需要重绘。
        view.invalidate()
    }
}

/** 可横滑的标签栏：每个标签显示状态点 + 标题 + 工作区标签 + 关闭；长按重命名；末尾「+」新建。 */
@Composable
private fun TabBar(
    tabs: List<TerminalTab>,
    activeTabId: String?,
    currentWorkspacePath: String,
    creating: Boolean,
    onSelect: (String) -> Unit,
    onLongPress: (TerminalTab) -> Unit,
    onClose: (TerminalTab) -> Unit,
    onNew: () -> Unit
) {
    val scrollState = rememberScrollState()
    val tabBounds = remember { mutableStateMapOf<String, Rect>() }
    var barWidth by remember { mutableIntStateOf(0) }

    LaunchedEffect(activeTabId, barWidth) {
        val id = activeTabId ?: return@LaunchedEffect
        if (barWidth <= 0) return@LaunchedEffect
        val bounds = snapshotFlow { tabBounds[id] }.filterNotNull().first()
        val left = bounds.left.toInt()
        val right = bounds.right.toInt()
        val visibleStart = scrollState.value
        val visibleEnd = visibleStart + barWidth
        val target = when {
            left < visibleStart -> left
            right > visibleEnd -> right - barWidth
            else -> return@LaunchedEffect
        }
        scrollState.animateScrollTo(target.coerceAtLeast(0))
    }

    Surface(
        color = AccessoryBg,
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { barWidth = it.width }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(horizontal = Spacing.md, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            tabs.forEach { tab ->
                val tabWs = tab.workspacePath?.trimEnd('/').orEmpty()
                val wsMismatch = tabWs.isNotEmpty() && currentWorkspacePath.isNotEmpty() && tabWs != currentWorkspacePath
                TabChip(
                    tab = tab,
                    selected = tab.id == activeTabId,
                    workspaceName = workspaceDisplayName(tab.workspacePath),
                    workspaceMismatch = wsMismatch,
                    onClick = { onSelect(tab.id) },
                    onLongPress = { onLongPress(tab) },
                    onClose = { onClose(tab) },
                    modifier = Modifier.onGloballyPositioned { tabBounds[tab.id] = it.boundsInParent() }
                )
            }
            // SSH 模式下新建需等服务器响应，等待期间显示转圈并禁用按钮，避免网络卡顿时重复点击连开多个标签。
            IconButton(onClick = onNew, enabled = !creating, modifier = Modifier.size(32.dp)) {
                if (creating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = TerminalGreen
                    )
                } else {
                    Icon(
                        FeatherIcons.Plus,
                        contentDescription = stringResource(R.string.common_new_tab),
                        tint = TerminalGreen,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabChip(
    tab: TerminalTab,
    selected: Boolean,
    workspaceName: String,
    workspaceMismatch: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val running = tab.runState is RunState.Running
    val dot = when {
        running -> TerminalGreen // 鲜明活跃绿
        tab.isBackground -> TerminalFg.copy(alpha = 0.5f)
        else -> TerminalFg.copy(alpha = 0.35f)
    }

    // 原版 风格深色 chrome：选中 = 蓝调高亮 + 加粗，未选中 = 深灰胶囊
    val bg = if (selected) AccentBlue.copy(alpha = 0.22f) else AccButtonBg.copy(alpha = 0.5f)
    val borderColor = if (selected) AccentBlue else Color.Transparent
    val fg = if (selected) Color.White else TerminalFg
    // 运行中标签仅在选中态显示关闭键，防止滑屏或切换标签时误杀后台任务。
    val showCloseButton = selected || !running

    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = borderColor,
                shape = RoundedCornerShape(8.dp)
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongPress)
            .padding(start = Spacing.md, end = if (showCloseButton) 6.dp else Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 运行状态指示点（激活且运行时带微发光外圈）
        Box(
            modifier = Modifier
                .size(if (selected && running) 10.dp else 8.dp)
                .clip(CircleShape)
                .background(dot)
                .then(
                    if (selected && running) Modifier.border(1.5.dp, dot.copy(alpha = 0.4f), CircleShape)
                    else Modifier
                )
        )
        Text(
            text = tab.title,
            color = fg,
            fontFamily = TerminalMono,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
        if (workspaceName.isNotEmpty()) {
            Text(
                text = workspaceName,
                color = if (workspaceMismatch) MaterialTheme.semanticColors.warning else fg.copy(alpha = 0.6f),
                fontFamily = TerminalMono,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showCloseButton) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    FeatherIcons.X,
                    contentDescription = stringResource(R.string.terminal_close_tab),
                    tint = if (selected) AccentBlue else TerminalFg.copy(alpha = 0.5f),
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

private data class TerminalViewStyleKey(
    val textSizePx: Int,
    val fontPath: String,
    val themeId: String,
    val cursorStyle: Int
)

private fun applyTerminalColors(
    view: TerminalView,
    tab: TerminalTab,
    settings: TerminalSettings
) {
    val preset = settings.theme
    TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND] = preset.background
    TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND] = preset.foreground
    TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_CURSOR] = preset.cursor
    for (i in 0 until minOf(16, preset.ansiColors.size)) {
        TerminalColors.COLOR_SCHEME.mDefaultColors[i] = preset.ansiColors[i]
    }

    tab.session.emulator?.mColors?.let { colors ->
        colors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND] = preset.background
        colors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND] = preset.foreground
        colors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] = preset.cursor
        for (i in 0 until minOf(16, preset.ansiColors.size)) {
            colors.mCurrentColors[i] = preset.ansiColors[i]
        }
    }

    when (val client = tab.client) {
        is AppTerminalSessionClient -> client.cursorStyle = settings.cursorStyle
        is RemoteTerminalSessionManager.AppRemoteSessionClient -> client.cursorStyle = settings.cursorStyle
    }
    tab.session.emulator?.setCursorStyle()

    view.onScreenUpdated()
    view.invalidate()
}

/** Termux TerminalView 的 Compose 包装：渲染与输入全部由该开源组件负责。 */
@Composable
private fun TerminalSurface(
    tab: TerminalTab,
    viewModel: TerminalViewModel,
    settings: TerminalSettings
) {
    val preset = settings.theme
    val bgColor = Color(preset.background)
    // 字号单一事实源：捏合缩放只改这里（预览），手势结束才落盘；设置面板的改动反向同步进来。
    var liveFontSizeSp by remember { mutableIntStateOf(settings.fontSizeSp) }
    LaunchedEffect(settings.fontSizeSp) { liveFontSizeSp = settings.fontSizeSp }

    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor),
        factory = { ctx ->
            val view = TerminalView(ctx, null)
            view.setBackgroundColor(preset.background)
            val density = ctx.resources.displayMetrics.density
            val textSizePx = (liveFontSizeSp * density).toInt()
            view.setTextSize(textSizePx)
            view.setTypeface(TerminalFontManager.loadTypeface(ctx, settings.fontPath) ?: Typeface.MONOSPACE)
            view.tag = TerminalViewStyleKey(textSizePx, settings.fontPath, settings.themeId, settings.cursorStyle)
            view.setTerminalViewClient(
                AppTerminalViewClient(
                    context = ctx,
                    viewProvider = { view },
                    modifiers = viewModel.modifiers,
                    currentFontSizeSp = { liveFontSizeSp },
                    onFontSizeCommit = { sp ->
                        liveFontSizeSp = sp
                        viewModel.setFontSize(sp)
                    }
                )
            )
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            tab.view = view
            view.attachSession(tab.session)

            applyTerminalColors(view, tab, settings)
            // 新标签的 View 可能还没挂上窗口，直接 requestFocus 会被系统忽略；
            // 挂载后再请求焦点并重启输入法，键盘才会跟着切到新标签。
            view.post {
                if (view.isAttachedToWindow) {
                    view.requestFocus()
                    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.restartInput(view)
                }
            }
            view
        },
        update = { view ->
            val density = view.context.resources.displayMetrics.density
            val targetTextSize = (liveFontSizeSp * density).toInt()
            val prevKey = view.tag as? TerminalViewStyleKey
            val nextKey = TerminalViewStyleKey(targetTextSize, settings.fontPath, settings.themeId, settings.cursorStyle)
            if (prevKey == null || prevKey.textSizePx != nextKey.textSizePx || prevKey.fontPath != nextKey.fontPath) {
                view.setTextSize(targetTextSize)
                view.setTypeface(TerminalFontManager.loadTypeface(view.context, settings.fontPath) ?: Typeface.MONOSPACE)
            }
            // 仅在 (themeId, cursorStyle) 真正变化时才重写色表与光标，避免 revision 重组反复覆写全局配色。
            if (prevKey == null || prevKey.themeId != nextKey.themeId || prevKey.cursorStyle != nextKey.cursorStyle) {
                view.setBackgroundColor(preset.background)
                applyTerminalColors(view, tab, settings)
            }
            if (prevKey != nextKey) view.tag = nextKey
        },
        onRelease = { view ->
            if (tab.view === view) tab.view = null
        }
    )
}

@Composable
private fun StatusView(
    loading: Boolean,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(Spacing.lg),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(Spacing.md))
        }
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(Spacing.lg))
            Button(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/** 把容器初始化进度状态映射为 Loading 阶段展示给用户的文案。 */
private fun containerInitMessage(context: Context, state: ContainerInitState): String = when (state) {
    is ContainerInitState.CleaningOldRootfs ->
        context.getString(R.string.terminal_cleaning_old_container, state.processed)
    is ContainerInitState.ExtractingRootfs ->
        context.getString(R.string.terminal_extracting_env, state.processed)
    is ContainerInitState.InstallingPackages ->
        context.getString(R.string.terminal_installing_packages, state.line ?: "")
    is ContainerInitState.Failed ->
        context.getString(R.string.terminal_preparing_env_failed, state.reason)
    ContainerInitState.Idle, ContainerInitState.Ready ->
        context.getString(R.string.terminal_preparing_env_first_run)
}


/** 键盘弹起后可用高度低于该值时，收起终端页的顶栏与标签栏（横屏手机、窄分屏）。 */
internal const val TERMINAL_COMPACT_HEIGHT_THRESHOLD_DP = 320f

/**
 * 是否收起终端页的顶栏与标签栏。
 *
 * 终端内容区在 Column 里按 weight 占剩余高度；顶栏、标签栏与底部键盘内边距都是固定开销。
 * 横屏键盘弹起时屏幕高度减去键盘高度后往往只剩一百多 dp，固定开销会把内容区压到 0，
 * TerminalView 拿不到尺寸，输入与回车都不会生效。收起顶栏与标签栏把高度还给终端。
 */
internal fun shouldCollapseTerminalChrome(screenHeightDp: Int, imeHeightDp: Float): Boolean =
    imeHeightDp > 0f && screenHeightDp - imeHeightDp < TERMINAL_COMPACT_HEIGHT_THRESHOLD_DP

/** 原版 风格终端顶栏：圆形按钮 + 居中 Mono 标题与工作区副标（Aharou 移植）。 */
@Composable
private fun TerminalTopBar(
    embedded: Boolean,
    workspaceName: String,
    searchActive: Boolean,
    onClose: () -> Unit,
    onToggleSearch: () -> Unit,
    onClear: () -> Unit,
    onTools: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(TerminalBg)
            // 顶栏是自绘的（不是 M3 TopAppBar），而 Scaffold 的 contentWindowInsets 已置零，
            // 不自己避让状态栏就会被系统栏盖住上半截。
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircleIconButton(
            icon = FeatherIcons.X,
            contentDescription = stringResource(if (embedded) R.string.common_close else R.string.common_back),
            tint = TerminalFg,
            onClick = onClose,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                stringResource(R.string.terminal_title),
                color = TerminalFg,
                fontFamily = TerminalMono,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (workspaceName.isNotEmpty()) {
                Text(
                    text = workspaceName,
                    color = TerminalFg.copy(alpha = 0.6f),
                    fontFamily = TerminalMono,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        CircleIconButton(
            icon = FeatherIcons.Search,
            contentDescription = stringResource(R.string.terminal_search_logs),
            tint = if (searchActive) AccentBlue else TerminalFg,
            onClick = onToggleSearch,
        )
        Spacer(modifier = Modifier.width(8.dp))
        CircleIconButton(
            icon = Icons.Default.Brush,
            contentDescription = stringResource(R.string.terminal_clear_screen),
            tint = TerminalGreen,
            onClick = onClear,
        )
        Spacer(modifier = Modifier.width(8.dp))
        CircleIconButton(
            icon = FeatherIcons.Settings,
            contentDescription = stringResource(R.string.terminal_settings_title),
            tint = TerminalFg,
            onClick = onTools,
        )
    }
}

/** 圆形图标按钮（Minis 顶栏样式）。 */
@Composable
private fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(TopButtonBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
    }
}
