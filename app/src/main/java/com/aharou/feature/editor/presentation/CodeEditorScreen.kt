package com.aharou.feature.editor.presentation

import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.editor.data.EditorSettings
import com.aharou.feature.editor.domain.EditorSessionManager
import com.aharou.feature.editor.domain.PluginCompletionLanguage
import com.aharou.feature.editor.domain.PluginCompletionStore
import com.aharou.feature.editor.domain.TextMateSetup
import com.aharou.feature.editor.domain.diagnostics.EditorDiagnostics
import com.aharou.feature.editor.presentation.component.EditorCloseTabDialog
import com.aharou.feature.editor.presentation.component.EditorFileTitleBar
import com.aharou.feature.editor.presentation.component.EditorSaveConflictDialog
import com.aharou.feature.editor.presentation.component.EditorUnsavedDialog
import com.aharou.feature.editor.presentation.component.MarkdownPreviewWebView
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.Code
import compose.icons.feathericons.Eye
import compose.icons.feathericons.Navigation
import compose.icons.feathericons.Search
import compose.icons.feathericons.Save
import compose.icons.feathericons.Settings
import compose.icons.feathericons.X
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.ScrollEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry
import io.github.rosemoe.sora.text.UndoManager
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * 独立全屏代码编辑页。支持语法高亮、撤销/重做、底部符号快捷栏与保存；保存前比对磁盘指纹，文件被 AI 会话改过时弹冲突对话框而非静默覆盖。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodeEditorScreen(
    path: String,
    workspaceRoot: String,
    workspaceIdentity: String,
    onBack: () -> Unit,
    initialLine: Int = 0,
    embedded: Boolean = false,
    onAddSelectionToInput: (String) -> Unit,
    leaveGuard: EditorLeaveGuard? = null,
    pluginEntries: List<com.aharou.feature.plugin.domain.PluginUiEntry> = emptyList(),
    pluginLanguageTag: String = "zh-CN",
    onPluginEntry: (com.aharou.feature.plugin.domain.PluginUiEntry, com.aharou.feature.plugin.presentation.PluginEntryContext) -> Unit = { _, _ -> },
    viewModel: CodeEditorViewModel = hiltViewModel()
) = key(workspaceIdentity) {
    val session = remember(workspaceIdentity) { EditorSessionManager.forWorkspace(workspaceIdentity) }
    val tabs by session.tabs.collectAsStateWithLifecycle()
    val sessionActivePath by session.activePath.collectAsStateWithLifecycle()
    val snapshots by session.snapshots.collectAsStateWithLifecycle()
    LaunchedEffect(path) { session.open(path) }
    val activePath = sessionActivePath.ifBlank { path }
    // 定义跳转用「工作区内为 ~/workspace/…」的统一写法，当前路径也归一化后比对，
    // 免得同一个文件因为写法不同被当成两个路径、在标签栏里开出两份。
    val normalizedActivePath = viewModel.displayPath(activePath)
    DisposableEffect(viewModel, workspaceIdentity) {
        val generation = viewModel.bindWorkspace(workspaceRoot, workspaceIdentity)
        onDispose { viewModel.unbindWorkspace(generation) }
    }
    LaunchedEffect(workspaceIdentity, activePath) { viewModel.load(activePath) }
    val loadedState by viewModel.uiState.collectAsStateWithLifecycle()
    val state = if (viewModel.isShowing(workspaceRoot, workspaceIdentity, activePath)) loadedState else EditorUiState.Loading
    // 文档版本：只在装载出新文档时变，用于让编辑器按文档重建（见下面 key(documentVersion)）。
    val documentVersion = viewModel.documentVersion.collectAsStateWithLifecycle().value

    val editorRef = remember { mutableStateOf<CodeEditor?>(null) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    // 脏标记的 State 单独留一份引用：注册给宿主的回调要读「调用时」的值，不能捕获布尔快照。
    val dirtyState = remember { mutableStateOf(false) }
    var dirty by dirtyState
    // 已保存（或刚加载）的内容。脏标记按与它的差异判定，撤销回原样时才能自行复位。
    val restored = remember(activePath, documentVersion, state is EditorUiState.Success) {
        (state as? EditorUiState.Success)?.restore(session.snapshot(activePath))
    }
    val baselineText = remember(restored, documentVersion) { mutableStateOf(restored?.baselineContent.orEmpty()) }
    val dirtyTracker = remember(documentVersion) { EditorDirtyTracker() }
    val saveState = remember { EditorSaveState() }
    LaunchedEffect(documentVersion, restored) { if (restored != null) dirty = restored.dirty }
    val externalReload by viewModel.externalReload.collectAsStateWithLifecycle()
    LaunchedEffect(externalReload, activePath) { if (externalReload > 0 && !dirtyState.value) viewModel.forceReload(activePath) }
    // 待确认的离开动作（关页面 / 大屏右栏换文件），保存成功后执行。
    var pendingLeave by remember { mutableStateOf<PendingLeave?>(null) }
    var showUnsavedDialog by remember { mutableStateOf(false) }
    var showCloseTabDialog by remember { mutableStateOf(false) }
    var pendingCloseTab by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    val editorFind = remember { EditorFindState() }
    // 语言服务器挂载状态：只有挂上之后才提供「跳转到定义」（没装服务器 / 非收录语言的入口不该露出来）。
    var lspAttached by remember(activePath) { mutableStateOf(false) }
    // 跳定义拿到的目标（路径到行号，行号 1 基，供 [EditorSurface] 定位）；跨文件时先等目标文件加载完。
    var jumpTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var previewMode by remember { mutableStateOf(false) }
    // 光标行列状态只传给 EditorFileTitleBar 的局部读取点，不在 CodeEditorScreen 函数体内解包读取，
    // 避免每次敲键或移动光标都触发整页 CodeEditorScreen 重组。
    val cursorPosition = remember { mutableStateOf(1 to 1) }
    val isMarkdown = remember(activePath) {
        activePath.substringAfterLast('.', "").lowercase() in setOf("md", "markdown")
    }
    var editorBackground by remember { mutableStateOf<Color?>(null) }
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val saving by viewModel.saving.collectAsStateWithLifecycle()

    // 切换标签页时重置编辑态，避免旧文件的撤销/脏标记残留到新文件；带未保存快照的页恢复脏标记与光标。
    LaunchedEffect(activePath) {
        canUndo = false
        canRedo = false
        dirty = restored?.dirty ?: (session.snapshot(activePath)?.dirty == true)
        pendingLeave = null
        saveState.clearLeave()
        val snap = snapshots[activePath]
        cursorPosition.value = (snap?.cursorLine ?: 1) to (snap?.cursorColumn ?: 1)
        editorFind.close()
        previewMode = false
    }

    // 大屏右栏宿主（点文件树 / 点聊天里的路径链接）要换文件时，先过这里：无脏数据直接放行，
    // 有脏数据复用同一套保存提示，确认后再换，避免静默丢弃未保存的修改。
    LaunchedEffect(leaveGuard) {
        leaveGuard?.register { onLeave ->
            if (!dirtyState.value) {
                onLeave()
            } else {
                pendingLeave = PendingLeave(R.string.editor_save_and_switch, onLeave)
                showUnsavedDialog = true
            }
        }
    }
    // 脏状态实时上报给宿主。
    LaunchedEffect(leaveGuard, dirty) { leaveGuard?.isDirty = dirtyState.value }
    // 离开组合（右栏切到终端、收起等）时撤掉上报与处理，不拿旧状态拦人。
    DisposableEffect(leaveGuard) {
        onDispose {
            leaveGuard?.register(null)
            leaveGuard?.isDirty = false
        }
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val savedText = stringResource(R.string.editor_save_success)
    val saveFailedText = stringResource(R.string.editor_save_failed)
    val noDefinitionText = stringResource(R.string.editor_goto_definition_not_found)
    val latestActivePath by rememberUpdatedState(activePath)
    val latestBaselineText by rememberUpdatedState(baselineText)
    val latestDirtyTracker by rememberUpdatedState(dirtyTracker)
    val latestDocumentVersion by rememberUpdatedState(documentVersion)
    LaunchedEffect(viewModel, workspaceIdentity) {
        viewModel.saveEvents.collect { result ->
            val request = result.request
            if (request.workspaceIdentity != workspaceIdentity || !viewModel.accepts(request)) return@collect
            when (result) {
                is SaveResult.Success -> {
                    val currentEditor = editorRef.value
                    val text = currentEditor?.text?.toString()
                    if (request.path == latestActivePath) {
                        latestBaselineText.value = request.content
                        val stillDirty = text != request.content
                        if (!stillDirty && currentEditor != null) {
                            latestDirtyTracker.markClean(currentEditor.text.documentVersion)
                        } else {
                            latestDirtyTracker.invalidateCleanVersion()
                        }
                        dirty = stillDirty
                    }
                    Toast.makeText(context, savedText, Toast.LENGTH_SHORT).show()
                    saveState.complete(request, latestActivePath, text)?.invoke()
                }
                // 冲突仍可通过覆盖完成原请求，不能提前丢掉保存后的退出或切换动作。
                is SaveResult.Conflict -> saveState.conflict = result
                is SaveResult.Error -> {
                    saveState.failed(request)
                    Toast.makeText(context, result.detail ?: saveFailedText, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun requestSave() {
        val editor = editorRef.value ?: return
        val request = viewModel.createSaveRequest(activePath, editor.text.toString()) ?: return
        saveState.track(request, pendingLeave)
        pendingLeave = null
        viewModel.save(request)
    }

    fun handleBack() {
        if (editorFind.visible) {
            editorFind.close()
        } else if (dirty) {
            pendingLeave = PendingLeave(R.string.editor_save_and_exit) { onBack() }
            showUnsavedDialog = true
        } else {
            onBack()
        }
    }

    /** 把当前编辑器的内容/光标/滚动存进会话，供切走后再切回来恢复。 */
    fun captureSnapshot(editor: CodeEditor): EditorSessionManager.Snapshot {
        // 重载完成后旧视图才释放时，不能用新文档的基准把旧正文标成草稿。
        val saved = if (viewModel.documentVersion.value == documentVersion) {
            viewModel.savedBaseline(workspaceIdentity, activePath)
        } else null
        val baseline = saved?.content ?: baselineText.value
        // 先走 dirtyTracker O(1) 判干净态：未修改的大文件直接复用 baseline，免去整份 Content.toString() 分配。
        val isDirtyNow = dirtyTracker.isDirty(editor, baseline)
        val content = if (!isDirtyNow) baseline else editor.text.toString()
        return EditorSessionManager.Snapshot(
            content = content,
            dirty = isDirtyNow && content != baseline,
            cursorLine = editor.cursor.leftLine + 1,
            cursorColumn = editor.cursor.leftColumn + 1,
            scrollY = editor.offsetY,
            baselineContent = baseline,
            baselineFingerprint = saved?.fingerprint ?: restored?.takeIf { it.baselineContent == baseline }?.baselineFingerprint,
            format = saved?.format ?: checkNotNull(restored).format
        )
    }

    fun persistCurrentTab() {
        val snapshot = captureSnapshot(editorRef.value ?: return)
        dirty = snapshot.dirty
        session.saveSnapshot(activePath, snapshot)
    }

    fun switchTab(target: String) {
        if (target == activePath) return
        persistCurrentTab()
        editorFind.close()
        session.activate(target)
    }

    fun performCloseTab(target: String) {
        session.close(target)
        if (session.tabs.value.isEmpty()) onBack()
    }

    fun closeTab(target: String) {
        if (target == activePath) persistCurrentTab()
        if (session.snapshot(target)?.dirty == true) {
            pendingCloseTab = target
            showCloseTabDialog = true
        } else {
            performCloseTab(target)
        }
    }

    BackHandler(enabled = !showSettings && !previewMode) { handleBack() }
    BackHandler(enabled = showSettings) { showSettings = false }

    /**
     * 跳转到光标处符号的定义：同一个文件直接定位，跨文件先经 [EditorSessionManager] 打开目标文件再定位。
     * 没挂语言服务器、服务器超时、或没找到定义都只提示一句，不动编辑器内容。
     */
    fun jumpToDefinition() {
        val editor = editorRef.value ?: return
        scope.launch {
            val target = viewModel.findDefinition(editor)
            if (target == null) {
                Toast.makeText(context, noDefinitionText, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (target.path != normalizedActivePath) {
                persistCurrentTab()
                session.open(target.path)
            }
            jumpTarget = target.path to (target.line + 1)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {},
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onBackground
                    ),
                    navigationIcon = {
                        IconButton(onClick = { handleBack() }) {
                            Icon(
                                if (embedded) FeatherIcons.X else FeatherIcons.ArrowLeft,
                                contentDescription = stringResource(
                                    if (embedded) R.string.common_close else R.string.common_back
                                )
                            )
                        }
                    },
                    actions = {
                        val editable = state is EditorUiState.Success
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = editorFind::open, enabled = editable && !previewMode) {
                                Icon(FeatherIcons.Search, contentDescription = stringResource(R.string.editor_find))
                            }
                            if (lspAttached) {
                                IconButton(
                                    onClick = { jumpToDefinition() },
                                    enabled = editable && !previewMode
                                ) {
                                    Icon(
                                        FeatherIcons.Navigation,
                                        contentDescription = stringResource(R.string.editor_goto_definition)
                                    )
                                }
                            }
                            if (isMarkdown && editable) {
                                IconButton(onClick = {
                                    editorFind.close()
                                    previewMode = !previewMode
                                }) {
                                    Icon(
                                        if (previewMode) FeatherIcons.Code else FeatherIcons.Eye,
                                        contentDescription = stringResource(
                                            if (previewMode) R.string.editor_md_show_source
                                            else R.string.editor_md_preview
                                        )
                                    )
                                }
                            }
                            IconButton(
                                onClick = { editorRef.value?.undo() },
                                enabled = editable && canUndo
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Undo,
                                    contentDescription = stringResource(R.string.editor_undo)
                                )
                            }
                            IconButton(
                                onClick = { editorRef.value?.redo() },
                                enabled = editable && canRedo
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Redo,
                                    contentDescription = stringResource(R.string.editor_redo)
                                )
                            }
                            IconButton(
                                onClick = { requestSave() },
                                enabled = editable && dirty && !saving
                            ) {
                                if (saving) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        FeatherIcons.Save,
                                        contentDescription = stringResource(R.string.common_save)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { showSettings = true },
                                enabled = editable
                            ) {
                                Icon(
                                    FeatherIcons.Settings,
                                    contentDescription = stringResource(R.string.editor_settings)
                                )
                            }
                        }
                    }
                )
                if (editorFind.visible && state is EditorUiState.Success && !previewMode) {
                    EditorFindBar(editorFind)
                }
                HorizontalDivider(thickness = 0.5.dp)
                EditorFileTitleBar(
                    fileName = activePath.substringAfterLast('/'),
                    dirty = dirty,
                    cursorPosition = cursorPosition,
                    encoding = restored?.format?.encoding?.displayName.orEmpty()
                )
                if (tabs.size > 1) {
                    HorizontalDivider(thickness = 0.5.dp)
                    EditorTabBar(
                        tabs = tabs,
                        activePath = activePath,
                        activeDirty = dirty,
                        snapshots = snapshots,
                        onSelect = { switchTab(it) },
                        onClose = { closeTab(it) }
                    )
                }
                HorizontalDivider()
            }
        },
        bottomBar = {
            if (state is EditorUiState.Success && !previewMode) {
                EditorSymbolBar(
                    backgroundColor = editorBackground ?: MaterialTheme.colorScheme.background,
                    onInsert = { editorRef.value?.commitText(it) },
                    onIndent = { editorRef.value?.commitText("\t") },
                    onMoveLeft = { editorRef.value?.let { moveCursorHorizontally(it, forward = false) } },
                    onMoveRight = { editorRef.value?.let { moveCursorHorizontally(it, forward = true) } }
                )
            }
        }
    ) { padding ->
        val content = Modifier
            .fillMaxSize()
            .padding(padding)
        when (val s = state) {
            is EditorUiState.Loading -> CenterBox(content) { CircularProgressIndicator() }
            is EditorUiState.Success -> Box(modifier = content) {
                val document = checkNotNull(restored)
                val surfaceState = s.copy(content = document.content)
                // 按「文档」重建编辑器：大屏右栏常驻在聊天页里，切文件时这个组合位置不变，
                // AndroidView 的 factory 不会重跑，而内容与语法语言只在 factory 里设，
                // 不重建就会一直显示上一个文件的内容（标题已是新文件）。
                // 不用 activePath 作 key：路径先变、内容后到，会先用旧内容白建一次；
                // 也不用 content：保存成功后 ViewModel 会改写 uiState 的内容，那样每次保存都重建编辑器。
                key(documentVersion) {
                EditorSurface(
                    state = surfaceState,
                    modifier = Modifier.fillMaxSize(),
                    editorRef = editorRef,
                    settings = settings,
                    baselineText = baselineText,
                    dirtyTracker = dirtyTracker,
                    restored = document,
                    initialLine = jumpTarget?.takeIf { it.first == normalizedActivePath }?.second
                        ?: if (activePath == path) initialLine else 0,
                    onAddSelectionToInput = onAddSelectionToInput,
                    onBackgroundResolved = { editorBackground = it },
                    onSnapshot = { editor ->
                        if (activePath in session.tabs.value && saveState.retainSnapshot(activePath)) {
                            session.saveSnapshot(activePath, captureSnapshot(editor))
                        }
                    },
                    onCursorChanged = { l, c ->
                        val next = l to c
                        if (cursorPosition.value != next) cursorPosition.value = next
                    },
                    onContentChanged = { undo, redo, changed ->
                        if (latestActivePath == activePath && latestDocumentVersion == documentVersion) {
                            canUndo = undo
                            canRedo = redo
                            dirty = changed
                        }
                    },
                    editorFind = editorFind
                )
                }

                // 有语言服务器（Lua 等）时换上挂着 LSP 的编辑器语言，TextMate 继续负责着色；
                // 没装服务器 / 非收录语言则不上，保持原语言。
                val lspEditor = editorRef.value
                LaunchedEffect(lspEditor, activePath) {
                    val attachedEditor = lspEditor ?: return@LaunchedEffect
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        viewModel.detachLsp(attachedEditor, activePath)
                    }
                }
                val lspRevision by viewModel.lspRevision.collectAsStateWithLifecycle()
                LaunchedEffect(lspEditor, activePath, surfaceState.scopeName, lspRevision) {
                    lspAttached = false
                    val editor = lspEditor ?: return@LaunchedEffect
                    val scope = surfaceState.scopeName ?: return@LaunchedEffect
                    lspAttached = viewModel.attachLsp(editor, TextMateLanguage.create(scope, false))
                }
                // 没有语言服务器时（如 Python）退回容器内的轻量语法检查，同样画波浪线；
                // 两种都不影响正常编辑：容器未就绪、检查器未装、文件过大都安静跳过。
                // 有语言服务器时诊断留在 editor-lsp 内部，这里只负责清掉上个文件的行尾提示。
                LaunchedEffect(lspEditor, activePath, baselineText.value, lspAttached, settings.errorLens) {
                    EditorDiagnostics.refresh(
                        context,
                        lspEditor,
                        activePath,
                        baselineText.value.length,
                        lspAttached,
                        settings.errorLens
                    )
                }
                if (previewMode) {
                    // 预览覆盖在编辑器上方（编辑器保留在组合中不销毁，切回源码不丢状态）。
                    // 进入预览时快照编辑器当前文本，确保反映未保存的编辑。
                    val previewText = remember(previewMode) {
                        editorRef.value?.text?.toString() ?: surfaceState.content
                    }
                    MarkdownPreviewWebView(
                        text = previewText,
                        path = activePath,
                        onExitPreview = { previewMode = false },
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    )
                }
            }
            is EditorUiState.TooLarge -> CenterBox(content) {
                HintText(
                    stringResource(
                        R.string.editor_file_too_large,
                        s.sizeBytes / 1024 / 1024
                    )
                )
            }
            is EditorUiState.Binary -> CenterBox(content) {
                HintText(stringResource(R.string.editor_binary_unsupported))
            }
            is EditorUiState.Error -> CenterBox(content) {
                HintText(s.detail ?: stringResource(R.string.editor_load_failed))
            }
        }
    }

    if (showCloseTabDialog) {
        EditorCloseTabDialog(
            fileName = pendingCloseTab?.substringAfterLast('/') ?: "",
            onDiscard = {
                val target = pendingCloseTab
                showCloseTabDialog = false
                pendingCloseTab = null
                target?.let { performCloseTab(it) }
            },
            onDismiss = {
                showCloseTabDialog = false
                pendingCloseTab = null
            }
        )
    }

    saveState.conflict?.let { conflict ->
        EditorSaveConflictDialog(
            diskContent = conflict.diskContent,
            localContent = conflict.request.content,
            onOverwrite = {
                if (saveState.resolveConflict(conflict.request, overwrite = true)) {
                    viewModel.saveForce(conflict.request)
                }
            },
            onUseDisk = {
                if (saveState.resolveConflict(conflict.request, overwrite = false)) {
                    session.forget(conflict.request.path)
                    if (conflict.request.path == activePath) saveState.discardSnapshot(activePath)
                    viewModel.reloadFromDisk(conflict.request.path)
                }
            },
            onDismiss = { saveState.resolveConflict(conflict.request, overwrite = false) }
        )
    }

    if (showUnsavedDialog) {
        EditorUnsavedDialog(
            confirmLabelRes = pendingLeave?.confirmLabelRes ?: R.string.editor_save_and_exit,
            onSave = {
                showUnsavedDialog = false
                requestSave()
            },
            onDiscard = {
                showUnsavedDialog = false
                session.forget(activePath)
                saveState.discardSnapshot(activePath)
                pendingLeave?.let { leave ->
                    pendingLeave = null
                    leave.action()
                }
            },
            // 取消：丢掉待执行的离开动作，留在当前文件。
            onDismiss = {
                showUnsavedDialog = false
                pendingLeave = null
            }
        )
    }

    PluginSelectionAction(editorRef.value, activePath, pluginEntries, pluginLanguageTag, onPluginEntry)
    if (showSettings) {
        EditorSettingsScreen(onBack = { showSettings = false })
    }
    }
}

/** 顶部标签栏：多文件时才出现；点选切换、点 × 关闭，未保存的页名前带圆点。 */
@Composable
private fun EditorTabBar(
    tabs: List<String>,
    activePath: String,
    activeDirty: Boolean,
    snapshots: Map<String, EditorSessionManager.Snapshot>,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { tab ->
            val selected = tab == activePath
            val tabDirty = if (selected) activeDirty else snapshots[tab]?.dirty == true
            Row(
                modifier = Modifier
                    .padding(end = Spacing.xs)
                    .clip(RoundedCornerShape(Spacing.sm))
                    .background(
                        if (selected) MaterialTheme.colorScheme.surfaceContainerHigh
                        else MaterialTheme.colorScheme.surfaceContainer
                    )
                    .clickable { onSelect(tab) }
                    .padding(start = Spacing.sm, end = Spacing.xs, top = Spacing.xs, bottom = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (tabDirty) {
                    Text(
                        text = "●",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(end = 2.dp)
                    )
                }
                Text(
                    text = tab.trimEnd('/').substringAfterLast('/'),
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (selected) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clickable { onClose(tab) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        FeatherIcons.X,
                        contentDescription = stringResource(R.string.editor_close_tab),
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorSurface(
    state: EditorUiState.Success,
    modifier: Modifier,
    editorRef: MutableState<CodeEditor?>,
    settings: EditorSettings,
    baselineText: MutableState<String>,
    dirtyTracker: EditorDirtyTracker,
    onSnapshot: (CodeEditor) -> Unit,
    restored: EditorSessionManager.Snapshot,
    initialLine: Int = 0,
    onAddSelectionToInput: (String) -> Unit,
    onBackgroundResolved: (Color) -> Unit,
    onCursorChanged: (line: Int, column: Int) -> Unit,
    onContentChanged: (canUndo: Boolean, canRedo: Boolean, dirty: Boolean) -> Unit,
    editorFind: EditorFindState
) {
    // 与实际渲染出的 Compose 主题保持一致，而非跟随系统设置——应用内可单独切换主题。
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val themeSurface = MaterialTheme.colorScheme.surface
    // sora 的语法分析在后台线程跑，首帧必然还没上色。用一次渐显护住这段窗口，
    // 把「先纯文本后突然上色」的跳变变成内容渐现。
    var revealed by remember(state.content) { mutableStateOf(false) }
    LaunchedEffect(state.content) { revealed = true }
    val contentAlpha by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = HIGHLIGHT_REVEAL_MS),
        label = "editor-reveal"
    )

    // 用户自己滚过之后就不再自动定位到目标行。View 只创建一次，标记要用实例稳定的 State
    // 承载（factory 闭包捕获的是首次那个实例），换文件时由下面的 effect 显式复位。
    val scrolledByUser = remember { mutableStateOf(false) }

    // 记录当前已应用到编辑器的 (dark, themeSurface)：factory 创建首帧已经应用过一次主题配色，
    // 跳过首帧同值 LaunchedEffect，避免刚打开文件又立即全量重设 colorScheme 并重绘一次。
    val appliedThemeState = remember { mutableStateOf<Pair<Boolean, Color>?>(null) }

    AndroidView(
        modifier = modifier.graphicsLayer { alpha = contentAlpha },
        factory = { ctx ->
            TextMateSetup.applyTheme(dark)
            // sora 默认把 8 秒内的连续输入并成一条撤销记录，一次撤销会吞掉整段输入。
            UndoManager.setMergeTimeLimit(UNDO_MERGE_WINDOW_MS)
            InlineHintCodeEditor(ctx).apply {
                // sora 的 getScrollMaxY() 在 LayoutParams 为空或高度是 WRAP_CONTENT 时会跳过
                // verticalExtraSpaceFactor，底部额外滚动空间（下面那行设的半屏留白）就没了。
                // Compose 的 AndroidView 添加子 View 时用的正是默认 WRAP_CONTENT，必须显式改掉。
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                isEditable = true
                typefaceText = Typeface.MONOSPACE
                setTextSize(settings.fontSizeSp.toFloat())
                setWordwrap(settings.wordWrap)
                // 关闭光标移动动画：切换行/列时当前行高亮原位消失、目标位出现，不逐行滑动。
                isCursorAnimationEnabled = false
                // 行号左侧固定预留一点间距，避免数字贴边。
                setLineNumberMarginLeft(spToPx(ctx, LINE_NUMBER_MARGIN_SP))
                // 滚到底后仍可再上滑一段：额外视口空间为半屏（sora 默认值，显式固定）。
                verticalExtraSpaceFactor = VERTICAL_EXTRA_SPACE_FACTOR
                isBlockLineEnabled = settings.showIndentGuide
                nonPrintablePaintingFlags =
                    nonPrintableFlags(settings.showWhitespace, settings.showWrapArrow)
                colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
                applyThemedBackground(this, themeSurface)
                applyLineNumberBackground(this, dark)
                appliedThemeState.value = dark to themeSurface
                onBackgroundResolved(Color(colorScheme.getColor(EditorColorScheme.WHOLE_BACKGROUND)))
                state.scopeName?.let { scope ->
                    val language = TextMateLanguage.create(scope, false)
                    // 有插件词表匹配当前文件时包一层补全，其余行为仍由 TextMate 语言提供。
                    setEditorLanguage(
                        if (PluginCompletionStore.matches(state.path)) {
                            PluginCompletionLanguage(language, state.path)
                        } else {
                            language
                        }
                    )
                }
                // 先 setText 再订阅：初始设置不计入脏标记，只有用户后续编辑才触发。
                setText(state.content)
                if (state.content == baselineText.value) {
                    dirtyTracker.markClean(text.documentVersion)
                } else {
                    dirtyTracker.invalidateCleanVersion()
                }
                val editorView = this
                subscribeAlways(ContentChangeEvent::class.java) {
                    // UndoManager 先改文本、后移动栈指针，事件回调里同帧读 canUndo/canRedo 拿到的
                    // 是移动前的旧值（撤销后重做键不亮、撤销到底后撤销键仍亮），延后一帧才准。
                    editorView.post {
                        onContentChanged(
                            editorView.canUndo(),
                            editorView.canRedo(),
                            dirtyTracker.isDirty(editorView, baselineText.value)
                        )
                    }
                }
                subscribeAlways(SelectionChangeEvent::class.java) {
                    onCursorChanged(cursor.leftLine + 1, cursor.leftColumn + 1)
                }
                subscribeAlways(ScrollEvent::class.java) { event ->
                    // sora 在尺寸变化后会经 touchHandler 做一次滚动 clamp，事件 cause 同样是
                    // CAUSE_USER_DRAG 但首尾坐标相同（y=0->0）。编辑器刚打开就会连发几条这种
                    // 零位移事件，只看 cause 会把它们当成「用户已手动滚动」而放弃行号定位。
                    val moved = event.startY != event.endY || event.startX != event.endX
                    if (moved &&
                        (event.cause == ScrollEvent.CAUSE_USER_DRAG ||
                            event.cause == ScrollEvent.CAUSE_USER_FLING)
                    ) {
                        scrolledByUser.value = true
                    }
                }
                editorRef.value = this
                editorFind.attach(this)
                installAddToInputAction(this, ctx.getString(R.string.common_add_to_input), onAddSelectionToInput)
            }
        },
        onRelease = {
            onSnapshot(it)
            editorFind.release(it)
            if (editorRef.value === it) editorRef.value = null
            it.release()
        }
    )


    // 深浅主题切换时重设配色，而非重建编辑器——保住未保存内容与撤销栈。
    val editor = editorRef.value
    LaunchedEffect(dark, themeSurface, editor) {
        editor ?: return@LaunchedEffect
        val targetTheme = dark to themeSurface
        if (appliedThemeState.value == targetTheme) return@LaunchedEffect
        TextMateSetup.applyTheme(dark)
        editor.colorScheme = TextMateColorScheme.create(ThemeRegistry.getInstance())
        applyThemedBackground(editor, themeSurface)
        applyLineNumberBackground(editor, dark)
        editor.invalidate()
        appliedThemeState.value = targetTheme
        onBackgroundResolved(Color(editor.colorScheme.getColor(EditorColorScheme.WHOLE_BACKGROUND)))
    }

    LaunchedEffect(settings.fontSizeSp, editor) {
        editor?.setTextSize(settings.fontSizeSp.toFloat())
    }
    LaunchedEffect(settings.wordWrap, editor) {
        editor?.setWordwrap(settings.wordWrap)
    }
    // 从聊天区链接带行号打开时跳到目标行并滚动到可视区（行号 1 基，sora 为 0 基）。
    //
    // 必须等编辑器完成首次布局：ensurePositionVisible 按 getHeight() 算滚动量，而 onSizeChanged
    // 会按新尺寸 clamp 滚动偏移、自动换行下还会重建整个布局——宽高仍为 0 时跳的那一下会被随后的
    // 首次布局抹掉，表现就是「停在文件开头没跳过去」。
    //
    // 字号与自动换行读自 DataStore，真实值往往比首帧晚到，setTextSize / setWordwrap 同样重建布局
    // 打乱位置，所以它们也进 key 重新定位一次；用户自己滚动过之后（scrolledByUser）不再拽回目标行。
    LaunchedEffect(state.content, initialLine) { scrolledByUser.value = false }
    LaunchedEffect(editor, initialLine, state.content, settings.wordWrap, settings.fontSizeSp) {
        val editorView = editor ?: return@LaunchedEffect
        if (scrolledByUser.value) return@LaunchedEffect
        if (initialLine <= 0 && restored.cursorLine <= 1 && restored.cursorColumn <= 1 && restored.scrollY == 0) {
            return@LaunchedEffect
        }
        var frames = 0
        while ((editorView.width == 0 || editorView.height == 0) &&
            frames < LINE_JUMP_LAYOUT_WAIT_FRAMES
        ) {
            withFrameNanos { }
            frames++
        }
        if (editorView.width == 0 || editorView.height == 0 || scrolledByUser.value) {
            return@LaunchedEffect
        }
        val targetLine = if (initialLine > 0) initialLine else restored.cursorLine
        val line = (targetLine - 1).coerceIn(0, (editorView.lineCount - 1).coerceAtLeast(0))
        if (initialLine <= 0) {
            val column = (restored.cursorColumn - 1).coerceIn(0, editorView.text.getColumnCount(line))
            editorView.setSelection(line, column)
            onCursorChanged(line + 1, column + 1)
            scrollVerticallyTo(editorView, restored.scrollY.coerceIn(0, editorView.scrollMaxY.coerceAtLeast(0)))
            return@LaunchedEffect
        }
        // 定位后校验目标行是否真的停在期望位置，没停上就重试：布局重建（设置迟到、语法
        // 分析完成、自动换行重排）会把刚定好的位置冲掉，单次定位不够。
        var attempt = 0
        while (attempt < LINE_JUMP_MAX_ATTEMPTS && !scrolledByUser.value) {
            editorView.setSelection(line, 0)
            val desired = centerScrollOffset(editorView, line)
            if (desired != null) {
                scrollVerticallyTo(editorView, desired)
            } else {
                // 拿不到布局信息时退回官方的「仅保证可见」，无动画避免被布局重建打断在半路。
                editorView.ensurePositionVisible(line, 0, true)
            }
            repeat(LINE_JUMP_VERIFY_FRAMES) { withFrameNanos { } }
            val settled = if (desired != null) {
                abs(editorView.offsetY - desired) <= editorView.rowHeight
            } else {
                runCatching {
                    val layout = editorView.layout
                    line in layout.getLineNumberForRow(editorView.firstVisibleRow)..
                        layout.getLineNumberForRow(editorView.lastVisibleRow)
                }.getOrDefault(true)
            }
            if (settled) break
            attempt++
        }
    }
    LaunchedEffect(settings.showIndentGuide, editor) {
        editor?.isBlockLineEnabled = settings.showIndentGuide
    }
    LaunchedEffect(settings.showWhitespace, settings.showWrapArrow, editor) {
        editor?.nonPrintablePaintingFlags =
            nonPrintableFlags(settings.showWhitespace, settings.showWrapArrow)
    }
}

@Composable
private fun CenterBox(modifier: Modifier, content: @Composable () -> Unit) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(horizontal = Spacing.xl)
    )
}

/** 内容渐显时长：给后台语法分析留出窗口，同时不致于让用户觉得打开变慢。 */
private const val HIGHLIGHT_REVEAL_MS = 200

/** 撤销合并窗口：间隔超过它的输入不再并入上一条撤销记录，撤销才是分步的。sora 默认 8000ms。 */
private const val UNDO_MERGE_WINDOW_MS = 500L

/** 行号左侧预留间距（sp）。 */
private const val LINE_NUMBER_MARGIN_SP = 2f

/** 垂直额外视口空间系数（占编辑器高度的比例，取值 [0,1]），用于底部过度滚动。 */
private const val VERTICAL_EXTRA_SPACE_FACTOR = 0.5f

/** 带行号打开时等编辑器完成首次布局的最多帧数，避免宽高迟迟不就绪时死等。 */
private const val LINE_JUMP_LAYOUT_WAIT_FRAMES = 30

/** 定位后校验目标行是否停在期望位置的重试次数，以及每次校验前等待的帧数。 */
private const val LINE_JUMP_MAX_ATTEMPTS = 8
private const val LINE_JUMP_VERIFY_FRAMES = 3
