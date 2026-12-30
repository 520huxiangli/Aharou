package com.aharou.feature.git.presentation.component

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.GitStatusColors
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.core.ui.FloatingTabBar
import com.aharou.core.ui.FloatingTabItem
import com.aharou.feature.git.domain.CloneProgress
import com.aharou.feature.settings.presentation.component.settingsPageBackground
import com.aharou.feature.git.domain.model.GitStatus
import com.aharou.feature.git.domain.model.GitTab
import com.aharou.feature.git.presentation.GitViewModel
import com.aharou.feature.git.presentation.PreCommitCheckController
import com.aharou.feature.git.presentation.PullRequestViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.Download
import compose.icons.feathericons.Folder
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.GitCommit
import compose.icons.feathericons.Key
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.X
import compose.icons.feathericons.Zap
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitScreen(
    viewModel: GitViewModel,
    onNavigateToCredentials: () -> Unit,
    onNavigateBack: () -> Unit,
    onOpenFile: ((String) -> Unit)? = null,
    embedded: Boolean = false,
    /** CI 失败时把失败摘要交给当前会话的 AI；为 null（未接线）时不显示「让 AI 分析」入口。 */
    onAnalyzeWithAi: ((String) -> Unit)? = null
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    key(state.target) {
        GitScreenContent(viewModel, state, onNavigateToCredentials, onNavigateBack, onOpenFile, embedded, onAnalyzeWithAi)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GitScreenContent(
    viewModel: GitViewModel,
    state: GitViewModel.GitUiState,
    onNavigateToCredentials: () -> Unit,
    onNavigateBack: () -> Unit,
    onOpenFile: ((String) -> Unit)?,
    embedded: Boolean,
    onAnalyzeWithAi: ((String) -> Unit)?,
) {
    // 旧窗口销毁前仍可能收到点击，不能把它重新解释为新仓的操作。
    val target = state.target
    fun onRepo(action: GitViewModel.() -> Unit) {
        if (viewModel.isCurrent(target)) viewModel.action()
    }
    val prViewModel: PullRequestViewModel = hiltViewModel()
    val prState by prViewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 绑定目标并在进入仓库态或分支变化时刷新 PR 与 CI；切仓/未就绪/非仓库立即取消旧任务并清空旧卡片。
    LaunchedEffect(target, state.loading, state.notARepo, state.notReadyHint, state.status?.branch) {
        if (!state.loading && !state.notARepo && state.notReadyHint == null && target != null) {
            prViewModel.refresh(target, state.status?.branch)
        } else {
            prViewModel.bindTarget(null)
        }
    }

    // toast → Snackbar 一次性消费。
    LaunchedEffect(state.toast) {
        state.toast?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeToast()
        }
    }

    // 「温柔提示」：git 操作撞上未配置（署名 / 凭据）时不只报 toast，弹出引导去「凭据与署名」填写。
    state.setupGuide?.let { guide ->
        GitSetupGuideDialog(
            guide = guide,
            onGoFill = {
                viewModel.dismissSetupGuide()
                onNavigateToCredentials()
            },
            onDismiss = { viewModel.dismissSetupGuide() }
        )
    }

    var showCommitDialog by remember { mutableStateOf(false) }
    var showPullConfirm by remember { mutableStateOf(false) }
    var showMasterRenameConfirm by remember { mutableStateOf(false) }

    // 三个 tab 的滚动状态统一提升到页面层，聚合出「是否正在滚动」用于底部 tab 栏滚动弱化。
    val statusListState = rememberLazyListState()
    val branchesListState = rememberLazyListState()
    val logListState = rememberLazyListState()

    val pagerState = rememberPagerState { GitTab.entries.size }

    val tabsScrolling by remember {
        derivedStateOf {
            statusListState.isScrollInProgress ||
                branchesListState.isScrollInProgress ||
                logListState.isScrollInProgress
        }
    }

    // diff 视图：独立全屏页，不进入下方 GitScreen 的 Scaffold，避免双层顶栏。
    if (state.diffVisible) {
        DiffViewerScreen(
            diffData = state.diffData,
            filePath = state.diffPath,
            onBack = { viewModel.clearDiff() },
            onOpenInEditor = onOpenFile?.let { open ->
                { path: String -> open(repoRelativeToWorkspace(path, state.currentRepo, state.workspaceRoot)) }
            }
        )
        return
    }

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.git_title))
                        val currentRepo = state.currentRepo
                        // 仓库名只在需要区别时显示：有多个仓库可选，或当前仓库不是工作区根
                        // （说明正在用子目录里的仓库）。点一下弹出仓库选择弹层。
                        val root = state.workspaceRoot.trimEnd('/')
                        if (!state.notARepo && currentRepo != null &&
                            (state.repos.size > 1 || currentRepo.trimEnd('/') != root)
                        ) {
                            Row(
                                modifier = Modifier.clickable { viewModel.showRepoPicker() },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = repoDisplayName(currentRepo),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    imageVector = FeatherIcons.ChevronDown,
                                    contentDescription = stringResource(R.string.git_switch_repo),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            if (embedded) FeatherIcons.X else FeatherIcons.ArrowLeft,
                            contentDescription = stringResource(
                                if (embedded) R.string.common_close else R.string.common_back
                            )
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateToCredentials) {
                        Icon(FeatherIcons.Key, contentDescription = stringResource(R.string.git_credentials_and_identity))
                    }
                    IconButton(onClick = { viewModel.refresh() }, enabled = !state.busy) {
                        Icon(FeatherIcons.RefreshCw, contentDescription = stringResource(R.string.git_refresh))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
            if (!state.loading && !state.notARepo && state.notReadyHint == null && prState.visible) {
                PullRequestCard(
                    state = prState,
                    onRefresh = { prViewModel.refresh(target, state.status?.branch) },
                    onOpenTokenDialog = prViewModel::openTokenDialog,
                    onSaveToken = prViewModel::saveToken,
                    onDismissTokenDialog = prViewModel::dismissTokenDialog,
                    showAnalyze = onAnalyzeWithAi != null,
                    onAnalyze = {
                        prViewModel.buildFailureSummary()?.let { summary -> onAnalyzeWithAi?.invoke(summary) }
                    }
                )
            }
            when {
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                state.notReadyHint != null -> ContainerNotReadyState(
                    hint = state.notReadyHint,
                    onRetry = { viewModel.refresh() }
                )
                state.notARepo -> NotARepoState(
                    busy = state.busy,
                    cloneProgress = state.cloneProgress,
                    cloneProgressLabel = state.cloneProgress?.let(viewModel::formatCloneProgress),
                    isExternalWorkspace = state.isExternalWorkspace,
                    onInit = { onRepo { initRepo() } },
                    onClone = { name, url, full -> onRepo { cloneRepo(name, url, full) } },
                    onPickExisting = viewModel::showRepoPicker
                )
                else -> HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    when (GitTab.entries[page]) {
                        GitTab.STATUS -> StatusTab(
                            status = state.status,
                            busy = state.busy,
                            hasRemote = state.hasRemote,
                            hasIdentity = state.hasIdentity,
                            stashes = state.stashes,
                            stashesLoading = state.stashesLoading,
                            untrackedDirFiles = state.untrackedDirFiles,
                            untrackedDirLoading = state.untrackedDirLoading,
                            listState = statusListState,
                            onStage = { path -> onRepo { stage(path) } },
                            onUnstage = { path -> onRepo { unstage(path) } },
                            onStageAll = { onRepo { stageAll() } },
                            onUnstageAll = { onRepo { unstageAll() } },
                            onCommit = { showCommitDialog = true },
                            onPull = {
                                if (state.status?.hasChanges == true) showPullConfirm = true else onRepo { pull() }
                            },
                            onPush = { onRepo { push { showMasterRenameConfirm = true } } },
                            onFileDiff = { path -> onRepo { loadWorktreeDiff(path) } },
                            onStagedFileDiff = { path -> onRepo { loadStagedDiff(path) } },
                            onUntrackedDiff = { path -> onRepo { loadUntrackedDiff(path) } },
                            onRevert = { path, staged -> onRepo { revertFile(path, staged) } },
                            onRevertAll = { onRepo { revertAllUnstaged() } },
                            onDeleteUntracked = { path -> onRepo { deleteUntracked(path) } },
                            onToggleUntrackedDir = { path -> onRepo { toggleUntrackedDir(path) } },
                            onCopyPath = { path ->
                                scope.launch {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("git-path", path)))
                                    snackbarHostState.showSnackbar(context.getString(R.string.git_toast_path_copied))
                                }
                            },
                            onStashSave = { message, include -> onRepo { stashSave(message, include) } },
                            onStashPop = { index -> onRepo { stashPop(index) } },
                            onStashApply = { index -> onRepo { stashApply(index) } },
                            onStashDrop = { index -> onRepo { stashDrop(index) } },
                            onStashClear = { onRepo { stashClear() } },
                            onAbortMerge = { onRepo { abortMerge() } },
                            onUseOurs = { path -> onRepo { useOurs(path) } },
                            onUseTheirs = { path -> onRepo { useTheirs(path) } },
                            onAddToGitignore = { pattern -> onRepo { addToGitignore(pattern) } },
                            onNavigateToCredentials = onNavigateToCredentials
                        )
                        GitTab.BRANCHES -> BranchesTab(
                            branches = state.branches,
                            tags = state.tags,
                            branchesLoading = state.branchesLoading,
                            branchesLoaded = state.branchesLoaded,
                            checkoutLoading = state.checkoutLoading,
                            listState = branchesListState,
                            onLoadBranches = { onRepo { loadBranches() } },
                            onCheckout = { ref, remote -> onRepo { checkoutBranch(ref, remote) } },
                            onCreateBranch = { name, start, checkout -> onRepo { createBranch(name, start, checkout) } },
                            onDeleteBranch = { name -> onRepo { deleteBranch(name) } },
                            onDeleteRemoteBranch = { ref -> onRepo { deleteRemoteBranch(ref) } },
                            onRenameBranch = { old, new -> onRepo { renameBranch(old, new) } },
                            onMergeBranch = { name, noFf -> onRepo { mergeBranch(name, noFf) } },
                            onCreateTag = { name -> onRepo { createTag(name) } },
                            onDeleteTag = { name -> onRepo { deleteTag(name) } }
                        )
                        GitTab.LOG -> LogTab(
                            graph = state.graph,
                            commitFiles = state.commitFiles,
                            loadingCommit = state.loadingCommit,
                            graphLoadingMore = state.graphLoadingMore,
                            isShallowRepo = state.isShallowRepo,
                            unshallowing = state.unshallowing,
                            listState = logListState,
                            detailHash = state.commitDetailHash,
                            onOpenCommit = { hash -> onRepo { openCommitDetail(hash) } },
                            onCloseCommit = { onRepo { closeCommitDetail() } },
                            onFileDiff = { hash, path -> onRepo { loadCommitFileDiff(hash, path) } },
                            onLoadMore = { onRepo { loadMoreCommits() } },
                            onUnshallow = { onRepo { unshallowRepo() } },
                            onCreateBranchAtCommit = { name, hash -> onRepo { createBranch(name, hash, false) } },
                            onCreateTagAtCommit = { name, hash -> onRepo { createTag(name, hash) } },
                            onResetToCommit = { hash, mode -> onRepo { resetToCommit(hash, mode) } }
                        )
                    }
                }
            }
        }

        // 底部渐变蒙版 + 悬浮 tab 组：内容可滚动到屏幕底部穿过 tab 栏，被渐变遮罩（同主页输入框）。
        // 仅仓库态显示：加载中/容器未就绪/非仓库态时 HorizontalPager 未组合，点击 tab 无内容可切换。
        if (!state.loading && !state.notARepo && state.notReadyHint == null) {
            FloatingTabBar(
                pagerState = pagerState,
                items = listOf(
                    FloatingTabItem(FeatherIcons.Activity, stringResource(R.string.git_tab_status)),
                    FloatingTabItem(FeatherIcons.GitBranch, stringResource(R.string.git_tab_branches)),
                    FloatingTabItem(FeatherIcons.GitCommit, stringResource(R.string.git_tab_commits))
                ),
                maskColor = settingsPageBackground(),
                isScrolling = tabsScrolling,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
    }

    if (state.repoPickerVisible) {
        GitRepoPickerSheet(
            workspaceRoot = state.workspaceRoot,
            subdirs = state.subdirs,
            repos = state.repos,
            currentRepo = state.currentRepo,
            onSelect = { path -> onRepo { switchRepo(path) } },
            onDismiss = viewModel::hideRepoPicker
        )
    }

    if (showPullConfirm) {
        AlertDialog(
            onDismissRequest = { showPullConfirm = false },
            title = { Text(stringResource(R.string.git_pull)) },
            text = { Text(stringResource(R.string.git_pull_dirty_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showPullConfirm = false
                    onRepo { pull() }
                }) { Text(stringResource(R.string.git_pull_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { showPullConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    if (showMasterRenameConfirm) {
        AlertDialog(
            onDismissRequest = { showMasterRenameConfirm = false },
            title = { Text(stringResource(R.string.git_push_master_confirm_title)) },
            text = { Text(stringResource(R.string.git_push_master_confirm_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    showMasterRenameConfirm = false
                    onRepo { pushRenameMasterToMain() }
                }) { Text(stringResource(R.string.git_push_rename_to_main)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { showMasterRenameConfirm = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    TextButton(onClick = {
                        showMasterRenameConfirm = false
                        onRepo { pushDirectly() }
                    }) { Text(stringResource(R.string.git_push_keep_master)) }
                }
            }
        )
    }

    if (showCommitDialog) {
        val preCheck by viewModel.preCheck.collectAsStateWithLifecycle()
        CommitDialog(
            isGenerating = state.generatingCommitMessage,
            preCheck = preCheck,
            onRunChecks = { onRepo { runPreCommitChecks() } },
            onDismiss = {
                showCommitDialog = false
                onRepo { clearPreCheck() }
            },
            onGenerateAiMessage = { receive -> onRepo { generateCommitMessage(receive) } },
            onConfirm = { msg, amend ->
                showCommitDialog = false
                onRepo {
                    clearPreCheck()
                    commit(msg, amend)
                }
            }
        )
    }
}

@Composable
internal fun StatusMetric(label: String, count: Int, color: Color, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.semanticColors.mutedSurface,
        shape = RoundedCornerShape(Radius.md),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.sm)) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleMedium,
                color = color,
                fontFamily = FontFamily.Monospace,
                maxLines = 1
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
internal fun SectionHeader(text: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = Spacing.lg, top = Spacing.lg, end = Spacing.lg, bottom = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.semanticColors.subtleText,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * 状态码 → 配色（容器色 + 前景色）。
 *
 * 与多数 Git 客户端约定一致：新增=绿、修改=琥珀、删除=红、重命名/复制=蓝、未跟踪=灰、
 * 冲突=紫红、类型变更=青。仅取首字符判定，porcelain 的 X/Y 两列统一映射。
 * 前景色根据背景亮度自适应，避免浅灰等高明度背景配白字导致对比度不足。
 */
private fun statusColor(code: String): Pair<Color, Color> {
    val bg = when (code.firstOrNull()) {
        'A' -> GitStatusColors.Added            // 新增
        'M' -> GitStatusColors.Modified         // 修改
        'D' -> GitStatusColors.Deleted          // 删除
        'R', 'C' -> GitStatusColors.Renamed     // 重命名/复制
        '?' -> GitStatusColors.Untracked        // 未跟踪
        'U' -> GitStatusColors.Conflict         // 冲突
        'T' -> GitStatusColors.TypeChanged      // 类型变更
        else -> GitStatusColors.Default         // 兜底
    }
    val fg = if (bg.luminance() > 0.45f) Color(0xFF0F172A) else Color.White
    return bg to fg
}

@Composable
internal fun StatusChip(text: String) {
    val (bg, fg) = statusColor(text)
    Surface(
        color = bg,
        shape = RoundedCornerShape(Radius.pill),
        modifier = Modifier.size(width = 32.dp, height = 20.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text.take(2),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = fg
            )
        }
    }
}

@Composable
internal fun EmptyState(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * 克隆进度：拿到百分比就画线性进度条，否则退回转圈。
 *
 * git 开头的远端计数阶段（Counting/Compressing objects）只报远端进度、本地一个字节还没收到，
 * 这时还没有可展示的进度，所以两种形态都要留着。
 */
@Composable
private fun CloneProgressView(
    progress: CloneProgress?,
    label: String?,
) {
    val pct = progress?.percent
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        if (pct == null) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
        } else {
            LinearProgressIndicator(
                progress = { pct / 100f },
                modifier = Modifier.width(220.dp)
            )
        }
        Text(
            text = label ?: stringResource(R.string.git_cloning_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 非仓库态：文案 + 「初始化新仓库」/「克隆远程仓库」/「选择已有仓库」按钮（成功后自动刷新进仓库态）。 */
@Composable
private fun NotARepoState(
    busy: Boolean,
    cloneProgress: CloneProgress?,
    cloneProgressLabel: String?,
    isExternalWorkspace: Boolean,
    onInit: () -> Unit,
    onClone: (workspaceName: String, url: String, fullHistory: Boolean) -> Unit,
    onPickExisting: () -> Unit
) {
    var showCloneDialog by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            modifier = Modifier.padding(horizontal = Spacing.lg)
        ) {
            Text(
                stringResource(R.string.git_not_a_repo),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                stringResource(R.string.git_init_desc_primary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                stringResource(R.string.git_init_desc_secondary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (busy) {
                Spacer(Modifier.height(Spacing.sm))
                CloneProgressView(progress = cloneProgress, label = cloneProgressLabel)
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(onClick = onInit) {
                        Icon(FeatherIcons.GitBranch, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.git_init_repo))
                    }
                    FilledTonalButton(onClick = { showCloneDialog = true }) {
                        Icon(FeatherIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.git_clone_repo))
                    }
                }
                OutlinedButton(onClick = onPickExisting) {
                    Icon(FeatherIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(R.string.git_pick_existing_repo))
                }
            }
        }
    }

    if (showCloneDialog) {
        CloneRepoDialog(
            isExternalWorkspace = isExternalWorkspace,
            onDismiss = { showCloneDialog = false },
            onConfirm = { workspaceName, url, fullHistory ->
                showCloneDialog = false
                onClone(workspaceName, url, fullHistory)
            }
        )
    }
}

/** 从仓库 URL 推导默认工作区名（`.../Aharou.git` -> `Aharou`），供对话框预填。 */
private fun deriveWorkspaceName(url: String): String =
    url.trim().trimEnd('/').substringAfterLast('/').removeSuffix(".git")

@Composable
private fun CloneRepoDialog(
    isExternalWorkspace: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (workspaceName: String, url: String, fullHistory: Boolean) -> Unit
) {
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameTouched by remember { mutableStateOf(false) }
    var fullHistory by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Text(
                    text = stringResource(R.string.git_clone_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = Spacing.sm)
                )
                Text(
                    text = stringResource(R.string.git_clone_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isExternalWorkspace) {
                    Surface(
                        color = MaterialTheme.semanticColors.mutedSurface,
                        shape = RoundedCornerShape(Radius.md),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.git_clone_external_storage_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs)
                        )
                    }
                }
                AppTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = stringResource(R.string.git_clone_url_label),
                    placeholder = stringResource(R.string.git_clone_url_hint),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = if (nameTouched) name else deriveWorkspaceName(url),
                    onValueChange = {
                        name = it
                        nameTouched = true
                    },
                    label = stringResource(R.string.git_clone_workspace_label),
                    placeholder = stringResource(R.string.git_clone_workspace_hint),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = dialogTextFieldColors()
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { fullHistory = !fullHistory }
                        .padding(top = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = Spacing.sm)) {
                        Text(
                            text = stringResource(R.string.git_clone_shallow_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.git_clone_shallow_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    AppSwitch(
                        checked = fullHistory,
                        onCheckedChange = { fullHistory = it }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val trimmed = url.trim()
                    if (trimmed.isNotEmpty()) {
                        val wsName = if (nameTouched) name.trim() else deriveWorkspaceName(trimmed)
                        onConfirm(wsName.ifBlank { deriveWorkspaceName(trimmed) }, trimmed, fullHistory)
                    }
                },
                enabled = url.trim().isNotEmpty()
            ) {
                Text(stringResource(R.string.git_action_clone))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

@Composable
private fun CommitDialog(
    isGenerating: Boolean,
    preCheck: PreCommitCheckController.State,
    onRunChecks: () -> Unit,
    onDismiss: () -> Unit,
    onGenerateAiMessage: ((String) -> Unit) -> Unit,
    onConfirm: (String, Boolean) -> Unit
) {
    var message by remember { mutableStateOf("") }
    var amend by remember { mutableStateOf(false) }
    val commitTypes = remember {
        listOf("feat", "fix", "refactor", "chore", "docs", "style", "perf", "test")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.git_commit_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                // AI 生成按钮置于标题栏右侧，如同工具栏动作，轻量精致
                Surface(
                    color = if (isGenerating) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(Radius.pill),
                    modifier = Modifier.clickable(enabled = !isGenerating) {
                        onGenerateAiMessage { message = it }
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (isGenerating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                strokeWidth = 1.8.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.git_commit_generating),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            Icon(
                                FeatherIcons.Zap,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.git_commit_ai_generate),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                // 快捷前缀 Chip 胶囊列表（带微边框与圆角，选中/匹配当前前缀时高亮）
                val chipScrollState = rememberScrollState()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(chipScrollState),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    commitTypes.forEach { type ->
                        val isCurrentType = message.startsWith("$type:") || message.startsWith("$type(")
                        val chipBg = if (isCurrentType) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                        val chipFg = if (isCurrentType) MaterialTheme.colorScheme.onPrimaryContainer
                        else MaterialTheme.colorScheme.onSurfaceVariant
                        val borderStroke = if (isCurrentType) null
                        else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                        Surface(
                            color = chipBg,
                            shape = RoundedCornerShape(Radius.pill),
                            border = borderStroke,
                            modifier = Modifier.clickable {
                                val prefix = "$type: "
                                message = if (message.contains(": ")) {
                                    prefix + message.substringAfter(": ")
                                } else {
                                    prefix + message
                                }
                            }
                        ) {
                            Text(
                                text = type,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (isCurrentType) FontWeight.SemiBold else FontWeight.Normal,
                                color = chipFg,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                // 提交信息输入框
                AppTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = stringResource(R.string.git_commit_message),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = false,
                    minLines = 3,
                    colors = dialogTextFieldColors()
                )

                // 底部轻量设置栏：amend 开关
                Surface(
                    color = MaterialTheme.semanticColors.mutedSurface,
                    shape = RoundedCornerShape(Radius.md),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { amend = !amend }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.git_commit_amend),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        com.aharou.core.ui.AppSwitch(
                            checked = amend,
                            onCheckedChange = { amend = it }
                        )
                    }
                }

                // 提交前门禁：在容器里跑仓库自带的检查脚本（架构/迁移/技能），只读不拦提交。
                Text(
                    text = stringResource(
                        if (preCheck.running) R.string.git_precheck_running else R.string.git_precheck_run
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (preCheck.running) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(enabled = !preCheck.running) { onRunChecks() },
                )
                preCheck.text?.let { text ->
                    Surface(
                        color = MaterialTheme.semanticColors.mutedSurface,
                        shape = RoundedCornerShape(Radius.sm),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .heightIn(max = 140.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(Spacing.sm)
                        ) {
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = if (preCheck.passed) MaterialTheme.semanticColors.success
                                else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (message.isNotBlank()) onConfirm(message.trim(), amend) },
                enabled = message.isNotBlank() && !isGenerating
            ) { Text(stringResource(R.string.git_action_commit)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}
