package com.aharou

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import dagger.hilt.android.EntryPointAccessors
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.aharou.core.util.FileLogger
import com.aharou.core.util.openDocumentOutput
import com.aharou.core.util.PanelScriptImporter
import com.aharou.feature.agent.presentation.SharedIntakeHolder
import com.aharou.feature.agent.presentation.SharedIntakeEntryPoint
import com.aharou.feature.agent.presentation.component.ShareIntakeDialog
import com.aharou.feature.agent.presentation.component.copyUriToWorkspace
import com.aharou.feature.agent.presentation.component.toPendingAttachment
import com.aharou.feature.workspace.domain.FileAccessProvider
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.aharou.core.ui.BetaWatermark
import com.aharou.core.ui.ImageSource
import com.aharou.core.ui.ImageViewerHost
import com.aharou.core.ui.ImageViewerRequest
import com.aharou.core.ui.LocalImageViewer
import com.aharou.core.ui.PAGE_MOTION_MS
import com.aharou.core.ui.RootBackHandler
import com.aharou.core.ui.SplitPaneLayout
import com.aharou.core.ui.drawerWidth
import com.aharou.core.ui.isExpandedWidth
import com.aharou.core.ui.pageEnter
import com.aharou.core.ui.pageExit
import com.aharou.core.ui.rememberImageViewerState
import com.aharou.core.ui.rememberViewerDecodeSpec
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.component.AIChatPanel
import com.aharou.feature.agent.presentation.component.ChatDrawerContent
import com.aharou.feature.agent.presentation.component.DrawerSearchOpenRequest
import com.aharou.feature.agent.presentation.component.chatImageLoader
import com.aharou.feature.agent.presentation.component.openSentAttachment
import com.aharou.feature.editor.presentation.CodeEditorScreen
import com.aharou.feature.editor.presentation.rememberEditorWorkspaceIdentity
import com.aharou.feature.editor.presentation.EditorLeaveGuard
import com.aharou.feature.browser.presentation.BrowserScreen
import com.aharou.feature.git.presentation.GitViewModel
import com.aharou.feature.credentials.presentation.component.CredentialScreen
import com.aharou.feature.git.presentation.component.GitScreen
import com.aharou.feature.onboarding.data.OnboardingStatus
import com.aharou.feature.onboarding.domain.OnboardingCoordinator
import com.aharou.feature.onboarding.domain.OnboardingStateHolder
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.LocalOnboardingTargetRegistry
import com.aharou.feature.onboarding.presentation.OnboardingOverlay
import com.aharou.feature.onboarding.presentation.OnboardingTargetRegistry
import com.aharou.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aharou.feature.settings.data.repository.VoiceWakeSettingsRepository
import com.aharou.feature.voice.call.VoiceCallService
import com.aharou.feature.settings.data.repository.BackgroundSettingsRepository
import com.aharou.feature.settings.data.repository.ScreenOnSettingsRepository
import com.aharou.feature.settings.data.repository.ThemeSettingsRepository
import com.aharou.feature.settings.presentation.ChatSettingsViewModel
import com.aharou.feature.settings.presentation.UpdateCheckUiState
import com.aharou.feature.settings.presentation.component.githubReleaseUrl
import com.aharou.feature.settings.presentation.component.rememberSettingsViewModel
import com.aharou.feature.settings.presentation.component.AppThemeHost
import com.aharou.feature.settings.presentation.component.SettingsScreen
import com.aharou.feature.settings.presentation.component.rememberAppAppearance
import com.aharou.feature.settings.presentation.component.UpdateCheckDialog
import com.aharou.feature.settings.presentation.component.decodeBackgroundBitmap
import com.aharou.feature.settings.presentation.component.openUrl
import com.aharou.feature.settings.presentation.component.settingsPageBackground
import com.aharou.feature.terminal.domain.TerminalKeepaliveService
import com.aharou.feature.terminal.presentation.TerminalViewModel
import com.aharou.feature.terminal.presentation.component.TerminalScreen
import com.aharou.feature.workspace.presentation.WorkspaceViewModel
import com.aharou.feature.widget.WidgetActions
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.aharou.R

/** 桌面快捷方式的自定义 action，需与 res/xml/shortcuts.xml 及清单里的 intent-filter 保持一致。 */
private const val ACTION_NEW_CHAT = "com.aharou.intent.NEW_CHAT"
private const val ACTION_START_VOICE = "com.aharou.intent.START_VOICE"

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    /** 用于冷启动时在前台恢复常驻保活通知（App.onCreate 的启动可能被后台 FGS 限制挡掉）。 */
    @Inject
    lateinit var keepaliveSettings: KeepaliveSettingsRepository

    /** 语音唤醒开关：回到前台时用它补回常驻监听（进程重启后服务不会自己回来）。 */
    @Inject
    lateinit var voiceWakeSettings: VoiceWakeSettingsRepository

    @Inject
    lateinit var themeSettings: ThemeSettingsRepository

    @Inject
    lateinit var backgroundSettings: BackgroundSettingsRepository

    /** 屏幕常亮开关：只在 App 前台约束屏幕，切后台由系统自动失效。 */
    @Inject
    lateinit var screenOnSettings: ScreenOnSettingsRepository

    /** 语言偏好：attachBaseContext 时同步读取以应用 locale，变化时 recreate。 */
    @Inject
    lateinit var languageSettings: com.aharou.feature.settings.data.repository.LanguageSettingsRepository

    /** App 回到前台时，远程模式下若 SSH 断了触发重连。 */
    @Inject
    lateinit var remoteSshConnection: com.aharou.feature.agent.domain.container.RemoteSshConnection

    /** 全局主机指纹提醒：任意路径撞到未确认指纹时，App 根部弹「温柔提示」引导确认。 */
    @Inject
    lateinit var hostKeyVerifier: com.aharou.feature.agent.domain.container.SshHostKeyVerifier

    /** 外部分享文件的中转站；消费方在聊天面板。 */
    @Inject
    internal lateinit var sharedIntakeHolder: SharedIntakeHolder

    /** 分享文件要经它写进当前工作区（本地映射到宿主工作区，远程落到远程）。 */
    @Inject
    lateinit var fileAccessProvider: FileAccessProvider

    @Inject lateinit var executionModeHolder: com.aharou.feature.settings.data.repository.ExecutionModeHolder
    @Inject lateinit var imServiceRestore: com.aharou.feature.im.ImServiceRestore
    @Inject internal lateinit var voiceCallSession: com.aharou.feature.voice.call.VoiceCallSession
    @Inject internal lateinit var callBackgroundRepository: com.aharou.feature.voice.data.CallBackgroundRepository

    /** 三端（UI/AI Bash/交互终端）git 缺凭据统一弹窗桥：在 AIEditorApp 启动后监听 helper 的文件 IPC 请求。 */
    @Inject
    lateinit var credentialRequestBridge: com.aharou.feature.credentials.data.CredentialRequestBridge

    /** 首次启动引导的进度持久化。 */
    @Inject
    lateinit var onboardingRepository: com.aharou.feature.onboarding.data.OnboardingRepository

    /** 划词 / 桌面快捷方式等外部入口的一次性 Intent，交给 AppNavigation 落到具体界面。 */
    private val pendingExternalIntent = MutableStateFlow<Intent?>(null)

    /** 快捷方式「开始语音通话」：延到 onResume（Activity 已可见）再启动 microphone 型前台服务。 */
    private var pendingStartVoice = false

    override fun attachBaseContext(newBase: android.content.Context) {
        // 在 Activity 创建前同步应用用户选择的语言，确保冷启动也生效。
        // Hilt 尚未注入，直接从 SharedPreferences 同步读取。
        val tag = newBase.getSharedPreferences("language_prefs_sync", android.content.Context.MODE_PRIVATE)
            .getString("language_tag", null)
        val context = if (tag.isNullOrBlank()) {
            newBase
        } else {
            val config = android.content.res.Configuration(newBase.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(tag))
            newBase.createConfigurationContext(config)
        }
        super.attachBaseContext(context)
    }

    @Suppress("DEPRECATION") // 全局更新 application resources locale，createConfigurationContext 无法替代
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTask 复用本实例时 getIntent() 还指向旧的，必须显式接过来。
        setIntent(intent)
        handleShareIntent(intent)
        handleLaunchIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null || com.aharou.deeplink.AharouDeepLinks.isDeepLink(intent)) return
        val direct = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            // 「打开方式」来的文件把 URI 放在 data 里。
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> return
        }
        // 分享方只把 URI 塞进 clipData 的情况很常见（QQ/微信等按官方推荐这么做，EXTRA_STREAM 为空），
        // 只认 EXTRA_STREAM 会表现为「分享进来什么都没发生」：不导入、也不报错。
        val fromClip = intent.clipData?.let { clip ->
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }.orEmpty()
        val uris = direct.ifEmpty { fromClip }
        if (uris.isEmpty()) return
        // 切换语言会重建 Activity，正在复制的分享仍需送到同一个待确认队列。
        val app = applicationContext
        val intake = sharedIntakeHolder
        val access = fileAccessProvider
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            val scripts = mutableListOf<String>()
            val attachments = uris.mapNotNull { uri ->
                try {
                    val name = withContext(Dispatchers.IO) { PanelScriptImporter.queryDisplayName(app, uri) }
                    val pkg = if (PanelScriptImporter.maybePanelPackage(name)) PanelScriptImporter.parsePackage(app, uri) else null
                    val script = when {
                        pkg != null -> PanelScriptImporter.writePackageScript(app, pkg)
                        PanelScriptImporter.isPanelScript(name) -> PanelScriptImporter.import(app, uri)
                        else -> return@mapNotNull copyUriToWorkspace(app, uri, access).toPendingAttachment()
                    }
                    if (script != null) scripts += script
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w("MainActivity", "分享文件导入失败", e)
                }
                null
            }
            if (scripts.isNotEmpty()) {
                Toast.makeText(app, app.getString(R.string.share_script_imported, scripts.joinToString()), Toast.LENGTH_LONG).show()
            }
            val failed = uris.size - scripts.size - attachments.size
            if (failed > 0) {
                val message = app.getString(R.string.backup_import_failed) + " ($failed/${uris.size})"
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
            intake.awaitConfirm(attachments)
        }
    }

    /**
     * 接收划词（ACTION_PROCESS_TEXT）与桌面快捷方式的自定义 action。
     *
     * 划词文本与「新建对话」交给 [AppNavigation]——那里才有 NavController 与 Activity 级
     * [AIAgentViewModel]，能把文本落进聊天输入框、把页面切到聊天页。「开始语音通话」只置标志，
     * 等 onResume（Activity 可见）后再启动。
     */
    private fun handleLaunchIntent(intent: Intent?) {
        if (intent == null) return
        if (com.aharou.deeplink.AharouDeepLinks.accept(intent)) return
        when (intent.action) {
            ACTION_START_VOICE -> pendingStartVoice = true
            Intent.ACTION_PROCESS_TEXT, ACTION_NEW_CHAT,
            WidgetActions.ACTION_OPEN_CHAT -> pendingExternalIntent.value = intent
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 从冷启动闪屏主题恢复为应用主主题
        setTheme(R.style.Theme_AICode)
        // 绘制到系统状态栏/导航栏之下，让应用背景与系统栏融为一体（消除割裂的色块）。
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // 重建沿用旧 Intent；再次主动分享即使 URI 相同，也会经 onNewIntent 单独接收。
        if (savedInstanceState == null) {
            handleShareIntent(intent)
            handleLaunchIntent(intent)
        }

        // 监听语言偏好变化，更新 Application/Activity locale 后重建。
        lifecycleScope.launch {
            languageSettings.languageFlow.drop(1).distinctUntilChanged().collect { tag ->
                // 同步更新 Application context 的 Configuration，确保非 Activity 来源的
                // Resources（如 ViewModel 中 context.getString）也能拿到正确 locale。
                val app = applicationContext
                if (tag.isNullOrBlank()) {
                    // 跟随系统：重置为系统默认 Configuration
                    val sysConfig = android.content.res.Configuration(resources.configuration)
                    sysConfig.setLocale(java.util.Locale.getDefault())
                    app.resources.updateConfiguration(sysConfig, app.resources.displayMetrics)
                } else {
                    val config = android.content.res.Configuration(app.resources.configuration)
                    config.setLocale(java.util.Locale.forLanguageTag(tag))
                    app.resources.updateConfiguration(config, app.resources.displayMetrics)
                }
                recreate()
            }
        }
        // 屏幕常亮：窗口标志只在 Activity 可见时约束屏幕，退到后台系统自动放开，无需手动释放。
        lifecycleScope.launch {
            screenOnSettings.enabledFlow.collect { enabled ->
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        // API 30+：全局切到 ADJUST_NOTHING，由 rememberImeBottomInset() 接管键盘内边距。
        // 必须在 Activity 级别统一设置，不能在每个 composable 里各自 save/restore——
        // NavHost 过渡动画期间新旧页面共存，旧页面 dispose 恢复 softInputMode 会触发窗口重布局导致白屏。
        if (Build.VERSION.SDK_INT >= 30) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        setContent {
            val appearance = rememberAppAppearance(themeSettings)
            val view = LocalView.current
            SideEffect {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !appearance.darkTheme
                controller.isAppearanceLightNavigationBars = !appearance.darkTheme
            }

            AppThemeHost(appearance) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // 全局自定义背景图：叠在所有页面之上（水印效果），不拦触摸；弹窗是独立窗口，不受层级影响。
                    val bgPath by backgroundSettings.imagePathFlow.collectAsStateWithLifecycle(initialValue = null)
                    val bgAlpha by backgroundSettings.alphaFlow.collectAsStateWithLifecycle(initialValue = BackgroundSettingsRepository.DEFAULT_ALPHA)
                    Box(modifier = Modifier.fillMaxSize()) {
                        AppNavigation(
                            onboardingRepository = onboardingRepository,
                            pendingExternalIntent = pendingExternalIntent
                        )
                        // 免手通话的全屏页：盖在所有页面之上，只在真有一轮对话时出现
                        val callBackground by callBackgroundRepository.config.collectAsStateWithLifecycle(com.aharou.feature.voice.data.CallBackgroundRepository.Config())
                        com.aharou.feature.voice.presentation.VoiceCallScreen(voiceCallSession, callBackground)
                        // 全局凭据弹窗：覆盖所有页面，命令行 git 缺凭据在任意页面都能弹。
                        com.aharou.feature.credentials.presentation.component.GlobalCredentialDialogHost(
                            bridge = credentialRequestBridge
                        )
                        // 全局主机指纹确认：任意路径撞到未确认的 SSH 指纹时温柔引导确认（而非默默失败）。
                        com.aharou.feature.workspace.presentation.remote.HostKeyGlobalAlert(
                            verifier = hostKeyVerifier
                        )
                        if (bgPath != null && bgAlpha > 0f) {
                            val cfg = androidx.compose.ui.platform.LocalConfiguration.current
                            val density = androidx.compose.ui.platform.LocalDensity.current
                            val targetW = with(density) { cfg.screenWidthDp.dp.roundToPx() }.coerceAtLeast(1)
                            val targetH = with(density) { cfg.screenHeightDp.dp.roundToPx() }.coerceAtLeast(1)
                            val bitmap by produceState<ImageBitmap?>(initialValue = null, bgPath, targetW, targetH) {
                                value = kotlinx.coroutines.withContext(Dispatchers.IO) {
                                    decodeBackgroundBitmap(bgPath!!, targetW, targetH)
                                }
                            }
                            bitmap?.let {
                                Image(
                                    bitmap = it,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .alpha(bgAlpha)
                                )
                            }
                        }
                        // beta 包全局水印，置于最上层，不拦截触摸。
                        BetaWatermark()
                    }
                }
            }
        }

        // 此时处于前台，启动前台服务一定被允许：若用户曾开启常驻保活，补上通知。
        lifecycleScope.launch {
            if (keepaliveSettings.isEnabled()) {
                TerminalKeepaliveService.enablePersistent(this@MainActivity)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        imServiceRestore.restoreNapCatIfEnabled(this, lifecycleScope)
        // 远程模式回到前台时，若 SSH 断了立即触发重连，不等 supervisor 轮询
        if (executionModeHolder.currentMode() == com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH) {
            lifecycleScope.launch {
                runCatching { remoteSshConnection.tryReconnectIfDisconnected() }
            }
        }
        // 语音唤醒是常驻监听，但服务是 START_NOT_STICKY，装包 / 被系统清理后不会自己回来，
        // 而开关仍是「开」——不补这一下，用户看到的就是「开关开着、喊她不答应」。
        // microphone 型前台服务要求 App 可见才能启动，所以放在这里而不是 Application.onCreate。
        lifecycleScope.launch {
            runCatching {
                if (voiceWakeSettings.isEnabled() && !VoiceCallService.isRunning()) {
                    VoiceCallService.start(this@MainActivity, wakeMode = true)
                }
            }
        }
        // 快捷方式「开始语音通话」：确认 Activity 已可见（onResume）再启动，否则 Android 14+
        // 会拒绝启动 microphone 型前台服务。放在通话唤醒补启之后，让用户显式发起的通话优先。
        if (pendingStartVoice) {
            pendingStartVoice = false
            VoiceCallService.start(this)
        }
    }

    override fun onDestroy() { super.onDestroy() }

}

/** 大屏右栏默认占宽比，以及拖拽分栏的上下限——两边都至少留 30% 宽度。 */
private const val DEFAULT_PANE_SPLIT = 0.5f
private const val MIN_PANE_SPLIT = 0.3f
private const val MAX_PANE_SPLIT = 0.7f

/**
 * 根导航容器。
 *
 * [ModalNavigationDrawer] 放在 [NavHost] **外面**，使 Drawer 的生命周期独立于页面切换。
 *
 * 页面过渡统一走 [pageEnter] / [pageExit]。
 *
 * **注意**：终端页承载的是原生 TerminalView，历史上启用过渡曾导致「退出终端后立即点侧边栏白屏」——
 * 当时过渡期间新旧页面共存，旧页 dispose 把 softInputMode 切回 adjustResize 触发窗口重布局，
 * 与 Drawer 打开动画叠加后渲染管线中断。该路径已由 onCreate 统一设置 softInputMode 与
 * `rememberImeBottomInset` 的空 onDispose 兜住；若白屏复现，先把终端路由的过渡降级为 None 排除嫌疑。
 *
 * ViewModel 提升到这一层创建，以便 Drawer 内容和 AIChatPanel 共享同一实例。
 */
@Composable
fun AppNavigation(
    onboardingRepository: com.aharou.feature.onboarding.data.OnboardingRepository,
    pendingExternalIntent: MutableStateFlow<Intent?>
) {
    val navController = rememberNavController()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    // 用于判断当前路由：仅在聊天页允许 Drawer 手势。
    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route

    // 记录当前路由到全局，崩溃报告用它定位崩溃页面。
    LaunchedEffect(currentRoute) {
        AIEditorApp.currentRoute = currentRoute
    }

    // Activity 级别的 ViewModel——Drawer 和 AIChatPanel 共享同一个实例。
    val agentViewModel: AIAgentViewModel = hiltViewModel()
    val settingsViewModel: ChatSettingsViewModel = hiltViewModel()
    val workspaceViewModel: WorkspaceViewModel = hiltViewModel()
    val pluginHost = com.aharou.feature.plugin.presentation.rememberPluginHostState()
    // ── 首次启动引导 ──
    val onboardingStateHolder = remember { OnboardingStateHolder() }
    val onboardingUiState by onboardingStateHolder.state.collectAsStateWithLifecycle()
    val onboardingRegistry = remember { OnboardingTargetRegistry() }
    val onboardingScope = rememberCoroutineScope()
    val onboardingCoordinator = remember {
        OnboardingCoordinator(
            stateHolder = onboardingStateHolder,
            onPersist = { status ->
                onboardingRepository.markStatus(status)
            },
            scope = onboardingScope,
            onPersistStep = { step ->
                onboardingRepository.saveStep(step)
            }
        )
    }
    // 启动与「设置里重新运行引导」共用一条通道：状态一旦是 IN_PROGRESS 就从已存步骤续跑
    LaunchedEffect(Unit) {
        onboardingRepository.statusFlow.collect { status ->
            if ((status == null || status == OnboardingStatus.IN_PROGRESS) && !onboardingStateHolder.isActive) {
                onboardingCoordinator.initialize(OnboardingStatus.IN_PROGRESS, onboardingRepository.step())
            }
        }
    }

    // 续跑 / 重置后当前页可能不是该步所在页面：激活时先跳到该步路由，否则聚光圈找不到目标
    LaunchedEffect(onboardingUiState.active) {
        val route = onboardingUiState.step.route
        if (onboardingUiState.active && currentRoute != null && currentRoute != route) {
            navController.navigate(route) { launchSingleTop = true }
        }
    }

    androidx.lifecycle.compose.LifecycleResumeEffect(settingsViewModel) {
        settingsViewModel.checkUpdate(manual = false)
        onPauseOrDispose { }
    }

    // 返回键：抽屉开着先收起；否则退到后台而不是结束任务（理由见 RootBackHandler）。
    RootBackHandler(drawerOpen = drawerState.isOpen) { scope.launch { drawerState.close() } }

    // 侧边栏需要的数据。
    val currentWorkspace by workspaceViewModel.current.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(currentWorkspace) {
        // 远程模式连接未就绪时 currentWorkspace 为 null，不触发 setWorkspace，避免空路径点燃 session 加载
        val path = currentWorkspace?.path ?: return@LaunchedEffect
        agentViewModel.setWorkspace(path)
    }

    // 外部入口（划词 / 桌面快捷方式）投递过来的一次性 Intent：这里才有 NavController 与
    // Activity 级 agentViewModel，把请求落到具体界面。
    LaunchedEffect(Unit) {
        pendingExternalIntent.collect { intent ->
            pendingExternalIntent.value = null
            if (intent == null) return@collect
            when (intent.action) {
                Intent.ACTION_PROCESS_TEXT -> {
                    val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
                    FileLogger.i(
                        "MainActivity",
                        "划词入口：len=${text.length} " +
                            "readonly=${intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)}"
                    )
                    // 本轮只做「把文本送进聊天输入框」，不回填给原 App。
                    if (text.isNotBlank()) agentViewModel.updateInputDraft(text)
                    navController.navigate("chat") {
                        launchSingleTop = true
                        popUpTo("chat") { inclusive = false }
                    }
                }

                ACTION_NEW_CHAT -> {
                    // 等当前工作区就绪：newSession() 在工作区为空时直接返回，冷启动会落空。
                    var waited = 0
                    while (currentWorkspace?.path.isNullOrBlank() && waited < 3000) {
                        delay(50)
                        waited += 50
                    }
                    agentViewModel.newSession()
                    navController.navigate("chat") {
                        launchSingleTop = true
                        popUpTo("chat") { inclusive = false }
                    }
                }

                WidgetActions.ACTION_OPEN_CHAT -> {
                    // 桌面小组件的「点会话」：切到该会话再进聊天页。
                    val sessionId = WidgetActions.sessionId(intent)
                    if (sessionId != null) {
                        agentViewModel.selectSession(sessionId)
                        navController.navigate("chat") {
                            launchSingleTop = true
                            popUpTo("chat") { inclusive = false }
                        }
                    }
                }
            }
        }
    }

    // 侧边栏按文件夹（工作区）分成两层，要跨工作区的会话，不能只取当前工作区那份。
    val sessionsByWorkspace by agentViewModel.sessionsByWorkspace.collectAsStateWithLifecycle()
    val sessions = remember(sessionsByWorkspace) { sessionsByWorkspace.values.flatten() }
    val allWorkspaces by workspaceViewModel.workspaces.collectAsStateWithLifecycle()
    val currentSessionId by agentViewModel.currentSessionId.collectAsStateWithLifecycle()
    val agentStates by agentViewModel.agentStates.collectAsStateWithLifecycle()
    val awaitingPermissionSessionIds by agentViewModel.awaitingPermissionSessionIds.collectAsStateWithLifecycle()
    val subSessionsByParent by agentViewModel.subSessionsByParent.collectAsStateWithLifecycle()
    val expandedPaths by agentViewModel.expandedPaths.collectAsStateWithLifecycle()
    val expandingPath by agentViewModel.expandingPath.collectAsStateWithLifecycle()
    val fileOpPaths by agentViewModel.fileOpPaths.collectAsStateWithLifecycle()
    val browseState by agentViewModel.browseState.collectAsStateWithLifecycle()
    val browseClipboard by agentViewModel.browseClipboard.collectAsStateWithLifecycle()
    val pasteConflict by agentViewModel.pasteConflict.collectAsStateWithLifecycle()
    val chatSearchQuery by agentViewModel.chatSearchQuery.collectAsStateWithLifecycle()
    val chatSearchState by agentViewModel.chatSearchState.collectAsStateWithLifecycle()

    // ── 导出会话：SAF 保存文件 ──
    var pendingExportSessionId by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(currentRoute, currentSessionId, currentWorkspace?.path) {
        if (currentRoute == "chat") com.aharou.feature.agent.domain.suggestion.CareWorker.rememberChat(context, currentSessionId, currentWorkspace?.path)
    }
    val sessionExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val sessionId = pendingExportSessionId
        pendingExportSessionId = null
        if (uri != null && sessionId != null) {
            scope.launch {
                val os = context.contentResolver.openDocumentOutput(uri)
                if (os != null) {
                    agentViewModel.exportSession(sessionId, os) { success ->
                        Toast.makeText(
                            context,
                            context.getString(if (success) R.string.chat_export_session_done else R.string.chat_export_session_failed),
                            if (success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    Toast.makeText(context, context.getString(R.string.chat_export_session_failed), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ── 大屏（平板横屏及以上）布局 ──
    val expanded = isExpandedWidth()
    // 常驻侧栏只在聊天页开：终端 / 编辑器 / 设置都是全屏页，被侧栏挤窄反而难用。
    // 常驻侧栏只看窗口宽度：它只在聊天页展开，切到其他页会滑回去（见下方 sidebarWidth）。
    val permanentDrawer = expanded
    com.aharou.deeplink.AharouDeepLinkEffect(navController, agentViewModel, drawerState, permanentDrawer)

    // 大屏常驻栏没有抽屉开关，改用聊天页是否可见触发文件列表刷新。
    val sidebarVisible = if (permanentDrawer) currentRoute == "chat" else drawerState.isOpen
    LaunchedEffect(sidebarVisible) { if (sidebarVisible) agentViewModel.refreshBrowse() }

    // 右栏工作台：大屏下编辑器 / 终端 / Git 与聊天并排，窄窗仍走全屏路由。
    var paneKind by rememberSaveable { mutableStateOf(WorkbenchPaneKind.NONE) }
    var paneEditorPath by rememberSaveable { mutableStateOf("") }
    var paneEditorRoot by rememberSaveable { mutableStateOf("") }
    var paneEditorIdentity by rememberSaveable { mutableStateOf("") }
    val currentEditorIdentity by androidx.compose.runtime.rememberUpdatedState(rememberEditorWorkspaceIdentity(currentWorkspace?.path.orEmpty()))
    LaunchedEffect(currentEditorIdentity) { if (paneEditorIdentity != currentEditorIdentity && paneKind == WorkbenchPaneKind.EDITOR) paneKind = WorkbenchPaneKind.NONE }
    var paneEditorLine by rememberSaveable { mutableIntStateOf(0) }
    var paneSplit by rememberSaveable { mutableFloatStateOf(DEFAULT_PANE_SPLIT) }
    // 右栏编辑器有未保存修改时，换文件前先弹保存提示（窄窗全屏编辑器由返回键拦截，不经过这里）。
    val editorLeaveGuard = remember { EditorLeaveGuard() }

    // Aharou：浏览器面板 + 工具消息快捷入口（地球 / 在终端运行）
    // 面板只在用户主动打开时弹出；Agent 浏览网页的过程在底部小屏幕（浮动工具条缩略图）里围观。
    var browserSheetOpen by remember { mutableStateOf(false) }
    var terminalInitCommand by rememberSaveable { mutableStateOf<String?>(null) }

    // 右栏打开时返回键先收起它。编辑器有未保存修改时同样走离开确认，避免系统返回直接丢改动。
    BackHandler(
        enabled = expanded && currentRoute == "chat" &&
            paneKind != WorkbenchPaneKind.NONE && !drawerState.isOpen
    ) {
        if (paneKind == WorkbenchPaneKind.EDITOR) {
            editorLeaveGuard.requestLeave { paneKind = WorkbenchPaneKind.NONE }
        } else {
            paneKind = WorkbenchPaneKind.NONE
        }
    }

    val openFile: (String, Int, Boolean) -> Unit = openFile@{ filePath, line, fromDrawer ->
        val root = currentWorkspace?.path?.takeIf { it.isNotBlank() } ?: return@openFile
        val identity = currentEditorIdentity
        if (expanded) {
            val apply = {
                if (currentEditorIdentity == identity) {
                    paneEditorRoot = root
                    paneEditorIdentity = identity
                    paneEditorPath = filePath
                    paneEditorLine = line
                    paneKind = WorkbenchPaneKind.EDITOR
                }
            }
            if (paneKind == WorkbenchPaneKind.EDITOR && paneEditorPath == filePath && paneEditorIdentity == identity) {
                apply()
            } else {
                editorLeaveGuard.requestLeave(apply)
            }
            if (!permanentDrawer) scope.launch { drawerState.close() }
        } else {
            scope.launch { drawerState.close() }
            navController.navigate(
                "editor?path=${android.net.Uri.encode(filePath)}&root=${android.net.Uri.encode(root)}&identity=${android.net.Uri.encode(identity)}&line=$line&drawer=$fromDrawer"
            )
        }
    }

    // 文件树里点文件：图片进内置全屏查看器、APK 走系统安装器，其余仍进编辑器。
    val drawerImageViewerState = rememberImageViewerState()
    val drawerDecodeSpec = rememberViewerDecodeSpec()
    val drawerImageLoad = remember(agentViewModel.fileAccess, drawerDecodeSpec) {
        chatImageLoader(agentViewModel.fileAccess, drawerDecodeSpec.maxEdge, drawerDecodeSpec.maxPixels)
    }
    val openTreeEntry: (String) -> Unit = { path ->
        val name = path.trimEnd('/').substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        when {
            ext in PREVIEWABLE_IMAGE_EXTS -> drawerImageViewerState.show(
                ImageViewerRequest(listOf(ImageSource.ContainerPath(path)), name)
            )
            ext in INSTALLABLE_APK_EXTS -> scope.launch {
                openSentAttachment(
                    context,
                    AgentAttachment(
                        fileName = name,
                        containerPath = path,
                        localPath = "",
                        mimeType = APK_MIME_TYPE,
                        sizeBytes = 0L,
                        isImage = false
                    ),
                    agentViewModel.fileAccess
                )
            }
            else -> openFile(path, DrawerSearchOpenRequest.lineFor(path), true)
        }
    }

    // 终端 / Git：大屏在右栏内开合切换，窄窗跳全屏页。
    val openWorkbench: (WorkbenchPaneKind) -> Unit = { target ->
        if (expanded) {
            val next = if (paneKind == target) WorkbenchPaneKind.NONE else target
            // 从编辑器切走（含再点一次图标收起）同样会丢掉未保存的修改，走同一套确认。
            if (paneKind == WorkbenchPaneKind.EDITOR && next != WorkbenchPaneKind.EDITOR) {
                editorLeaveGuard.requestLeave { paneKind = next }
            } else {
                paneKind = next
            }
        } else {
            // 窄屏：跳全屏路由。若浏览器正以 sheet 形式开着，先收起它——
            // 否则路由过渡那几百毫秒里 sheet 与全屏页会同时合成，同一个 WebView 被抢挂载。
            if (target == WorkbenchPaneKind.BROWSER) browserSheetOpen = false
            val route = when (target) {
                WorkbenchPaneKind.TERMINAL -> "terminal"
                WorkbenchPaneKind.GIT -> "git"
                WorkbenchPaneKind.BROWSER -> "browser"
                else -> "chat"
            }
            navController.navigate(route)
        }
    }

    val browserOpener: (String) -> Unit = { url ->
        // 非 http(s) 协议（tel: / mailto: / market:// / intent: 等）得在 loadUrl 之前分流：
        // loadUrl 不触发 shouldOverrideUrlLoading，直接塞进 WebView 只会得到 ERR_UNKNOWN_URL_SCHEME。
        if (com.aharou.feature.browser.presentation.BrowserExternalSchemeHandler.shouldHandleExternally(url)) {
            com.aharou.feature.browser.presentation.BrowserExternalSchemeHandler.handle(context, url)
        } else {
            runCatching {
                if (url.isNotBlank()) agentViewModel.browserTabPool.selectOrCreateTabForURL(url)
            }
            // 右栏已经是浏览器时不再叠一层 sheet：同一个 WebView 被两个宿主同时挂载会互抢（BrowserWebView.update 的 re-parent）
            if (paneKind != WorkbenchPaneKind.BROWSER) browserSheetOpen = true
        }
    }
    val browserVm: com.aharou.feature.browser.presentation.BrowserViewModel = hiltViewModel()
    LaunchedEffect(Unit) { com.aharou.feature.browser.presentation.BrowserLaunchBus.requests.collect { url -> runCatching { browserVm.tabPool.selectOrCreateTabForURL(url) }; navController.navigate("browser") } }
    val terminalOpener: (String) -> Unit = { cmd ->
        terminalInitCommand = cmd
        openWorkbench(WorkbenchPaneKind.TERMINAL)
    }

    // 侧栏内容：modal 抽屉与大屏常驻栏共用同一份，不在两处重复几十行参数。
    val drawerBody: @Composable () -> Unit = {
        ChatDrawerContent(
            sessions = sessions, workspaces = allWorkspaces,
            sessionListLoaded = agentViewModel.sessionListLoaded.collectAsStateWithLifecycle().value,
            currentWorkspacePath = currentWorkspace?.path ?: "",
            currentSessionId = currentSessionId, sidebarVisible = sidebarVisible,
            agentStates = agentStates,
            awaitingPermissionSessionIds = awaitingPermissionSessionIds,
            subSessionsByParent = subSessionsByParent,
            browseState = browseState,
            expandedPaths = expandedPaths,
            expandingPath = expandingPath,
            fileOpPaths = fileOpPaths,
            clipboard = browseClipboard,
            pasteConflict = pasteConflict,
            onToggleExpand = { agentViewModel.toggleExpand(it) },
            onOpenFile = openTreeEntry,
            onRefreshBrowse = { agentViewModel.refreshBrowse() },
            onCreateFile = { parent, name ->
                agentViewModel.createBrowseFile(parent, name) { ok ->
                    if (!ok) toastFileOpFailed(context, R.string.file_browser_create_failed)
                }
            },
            onCreateFolder = { parent, name ->
                agentViewModel.createBrowseFolder(parent, name) { ok ->
                    if (!ok) toastFileOpFailed(context, R.string.file_browser_create_failed)
                }
            },
            onRenameEntry = { path, newName ->
                agentViewModel.renameBrowseEntry(path, newName) { ok ->
                    if (!ok) toastFileOpFailed(context, R.string.file_browser_rename_failed)
                }
            },
            onDeleteEntry = { path ->
                agentViewModel.deleteBrowseEntry(path) { ok ->
                    if (!ok) toastFileOpFailed(context, R.string.file_browser_delete_failed)
                }
            },
            onCopyEntry = { path, name -> agentViewModel.copyBrowseEntry(path, name) },
            onCutEntry = { path, name -> agentViewModel.cutBrowseEntry(path, name) },
            onAddToInput = { path -> agentViewModel.attachWorkspaceEntryToInput(path) },
            onPasteEntry = { targetDir, onResult -> agentViewModel.pasteBrowseEntry(targetDir, onResult) },
            onClearClipboard = { agentViewModel.clearBrowseClipboard() },
            onPasteOverwrite = { agentViewModel.pasteBrowseEntryOverwrite() },
            onCancelPasteOverwrite = { agentViewModel.clearPasteConflict() },
            onSelect = {
                agentViewModel.selectSession(it.id)
                if (!permanentDrawer) scope.launch { drawerState.close() }
            },
            onDelete = { agentViewModel.deleteSession(it.id) },
            onDeleteSessions = { agentViewModel.deleteSessions(it) },
            onRename = { session, title -> agentViewModel.renameSession(session.id, title) },
            onTogglePin = { agentViewModel.togglePinSession(it.id) },
            onExport = { session ->
                pendingExportSessionId = session.id
                val safeTitle = session.title.replace(Regex("[^\\w\\u4e00-\\u9fa5\\-]"), "_")
                sessionExportLauncher.launch("aharou-session-$safeTitle-${System.currentTimeMillis()}.tar.gz")
            },
            onExportAs = { session, format -> agentViewModel.exportSession(session.id, format) },
            onNavigateToSettings = {
                navController.navigate("settings")
                if (!permanentDrawer) scope.launch { drawerState.snapTo(DrawerValue.Closed) }
            },
            onConnectorDraft = { sid, root, name ->
                if (sid == agentViewModel.currentSessionId.value && root == workspaceViewModel.current.value?.path) {
                    val draft = agentViewModel.inputDraftOf(sid)
                    agentViewModel.updateInputDraft(draft + (if (draft.isBlank() || draft.last().isWhitespace()) "" else " ") + name + " ")
                    if (!permanentDrawer) scope.launch { drawerState.close() }
                }
            },
            onSuggestionSend = { sid, root, text ->
                if (sid == agentViewModel.currentSessionId.value && root == workspaceViewModel.current.value?.path) {
                    agentViewModel.enqueueAgentRequest(request = text, targetSessionId = sid, projectRoot = root)
                    if (!permanentDrawer) scope.launch { drawerState.close() }
                }
            },
            onSuggestionArtifact = com.aharou.feature.agent.presentation.component.rememberSuggestionArtifactOpener(agentViewModel.fileAccess) { sid, root -> sid == agentViewModel.currentSessionId.value && root == workspaceViewModel.current.value?.path },
            workspaceViewModel = workspaceViewModel,
            onStopCurrentSessions = { agentViewModel.stopAllAgents() },
            searchQuery = chatSearchQuery,
            searchState = chatSearchState,
            onSearchQueryChange = { agentViewModel.updateChatSearchQuery(it) },
            onClearSearch = { agentViewModel.clearChatSearch() },
            onOpenSearchHit = { hit ->
                agentViewModel.openChatSearchHit(hit)
                if (!permanentDrawer) scope.launch { drawerState.close() }
            }
        )
    }
    com.aharou.feature.plugin.presentation.PluginHostOverlay(pluginHost) { agentViewModel.currentSessionId.value }
    com.aharou.feature.plugin.presentation.PluginToolsHost(pluginHost) { pluginHost.closeToolbox() }
    val navBody: @Composable () -> Unit = {
        NavHost(
            navController = navController,
            startDestination = "chat",
            // 过渡期间退场页会向左移出自身区域，大屏下不夹住会画到左侧常驻会话侧栏上。
            modifier = Modifier.fillMaxSize().clipToBounds(),
            enterTransition = { pageEnter(forward = true) },
            exitTransition = { pageExit(forward = true) },
            popEnterTransition = { pageEnter(forward = false) },
            popExitTransition = { pageExit(forward = false) }
        ) {
            composable("chat") {
                // 聊天区内覆盖 LocalUriHandler：Markdown 链接点击默认经此 handler 派发。
                // http/https 链接与本地 .html 文件都送内置浏览器预览；其它文件路径跳编辑器；
                // mailto/tel 等非 http 网址仍走系统外部处理。
                val defaultUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                val fileUriHandler = remember(defaultUriHandler, expanded) {
                    FileAwareUriHandler(
                        delegate = defaultUriHandler,
                        onOpenUrl = browserOpener,
                        onOpenHtmlFile = { path, fallback ->
                            scope.launch {
                                val url = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val f = agentViewModel.fileAccess.copyToLocal(path)
                                        if (f.isFile) android.net.Uri.fromFile(f).toString() else null
                                    }.getOrNull()
                                }
                                if (url != null) browserOpener(url) else fallback()
                            }
                        },
                        onOpenFile = { filePath, line -> openFile(filePath, line, false) },
                    )
                }
                val paneOpen = expanded && paneKind != WorkbenchPaneKind.NONE
                SplitPaneLayout(
                    paneOpen = paneOpen,
                    paneSplit = paneSplit,
                    minSplit = MIN_PANE_SPLIT,
                    maxSplit = MAX_PANE_SPLIT,
                    onSplitChange = { paneSplit = it },
                    rightPane = {
                        WorkbenchPaneContent(
                            kind = paneKind,
                            editorPath = paneEditorPath,
                            editorLine = paneEditorLine,
                            editorRoot = paneEditorRoot, editorIdentity = paneEditorIdentity, currentEditorIdentity = currentEditorIdentity,
                            onClose = { paneKind = WorkbenchPaneKind.NONE },
                            onOpenFile = { path -> openFile(path, 0, false) },
                            editorLeaveGuard = editorLeaveGuard,
                            onAddSelectionToInput = { text ->
                                agentViewModel.attachEditorSelectionToInput(paneEditorPath, text)
                            },
                            onSendToChat = { text -> agentViewModel.updateInputDraft(text) }, onTakeoverAgent = { agentViewModel.stopAgent() }, pluginHost = pluginHost,
                        )
                    },
                    leftPane = {
                        CompositionLocalProvider(
                            androidx.compose.ui.platform.LocalUriHandler provides fileUriHandler,
                            com.aharou.feature.browser.presentation.LocalBrowserOpener provides browserOpener,
                            com.aharou.feature.terminal.presentation.component.LocalTerminalOpener provides terminalOpener,
                            com.aharou.feature.agent.presentation.component.LocalToolPreviewOpener provides
                                { msg: com.aharou.feature.agent.presentation.AgentUIMessage ->
                                    com.aharou.feature.agent.presentation.component.ToolCallPreviewHolder.current = msg
                                    navController.navigate("toolDetail")
                                },
                        ) {
                            // 背景图铺在 AIChatPanel 之下（它的 Scaffold 已改透明）；
                            // 没设背景图时这层就是主题底色，观感与改动前一致。
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                            ) {
                            val chatAppearance =
                                com.aharou.feature.agent.presentation.component.LocalChatAppearance.current
                            com.aharou.core.ui.ChatBackgroundLayer(
                                imageName = chatAppearance.backgroundImagePath,
                                blurDp = chatAppearance.backgroundBlurDp,
                                dim = chatAppearance.backgroundDim
                            )
                            AIChatPanel(
                                viewModel = agentViewModel,
                                settingsViewModel = settingsViewModel,
                                onOpenDrawer = { scope.launch { drawerState.open() } },
                                showMenuButton = !permanentDrawer,
                                onNavigateToTerminal = { openWorkbench(WorkbenchPaneKind.TERMINAL) },
                                onNavigateToGit = { openWorkbench(WorkbenchPaneKind.GIT) },
                                onNavigateToBrowser = { openWorkbench(WorkbenchPaneKind.BROWSER) },
                                onNavigateToShared = { navController.navigate("shared") },
                                terminalActive = paneOpen && paneKind == WorkbenchPaneKind.TERMINAL,
                                gitActive = paneOpen && paneKind == WorkbenchPaneKind.GIT, browserActive = paneOpen && paneKind == WorkbenchPaneKind.BROWSER,
                                pluginHost = pluginHost,
                                onboardingStep = if (onboardingUiState.active) onboardingUiState.step else null,
                                onSelectModelInOnboarding = {
                                    if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_CHOOSE_MODEL) {
                                        onboardingCoordinator.nextStep()
                                    }
                                },
                                onDismissModelSheetInOnboarding = {
                                    if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_CHOOSE_MODEL) {
                                        onboardingCoordinator.goToStep(OnboardingStep.OPEN_MODEL_PICKER)
                                    }
                                }
                            )
                            }
                        }
                    },
                    overlay = {
                        if (browserSheetOpen && paneKind != WorkbenchPaneKind.BROWSER) {
                            com.aharou.feature.browser.presentation.BrowserSheet(
                                tabPool = agentViewModel.browserTabPool,
                                onDismiss = { browserSheetOpen = false },
                            )
                        }
                    },
                )
            }
            composable("settings") {
                // 只在进入设置时才取 Activity 级实例，和各设置分区共用，避免首页提前扫描技能和镜像。
                SettingsScreen(
                    viewModel = rememberSettingsViewModel(),
                    onNavigateBack = {
                        navController.popBackStack()
                        // 大屏返回聊天页后侧栏本就常驻，不再弹 modal 抽屉。
                        if (!expanded) scope.launch { drawerState.open() }
                    },
                    onRestartOnboarding = { navController.popBackStack("chat", false); onboardingCoordinator.resetAndStart() },
                    onStopAllAndCloseTerminal = { agentViewModel.stopAllAndCloseTerminal() },
                    onboardingStep = onboardingUiState.step.takeIf { onboardingUiState.active },
                    onOnboardingModelAdded = {
                        if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_FETCH_DIALOG) {
                            navController.popBackStack()
                            onboardingCoordinator.nextStep()
                        }
                    },
                    onOnboardingDismissFetchDialog = {
                        if (onboardingUiState.active && onboardingUiState.step == OnboardingStep.SIMULATE_FETCH_DIALOG) {
                            onboardingCoordinator.goToStep(OnboardingStep.PROVIDER_FETCH_MODELS)
                        }
                    }
                )
            }
            composable("terminal") { entry ->
                val terminalViewModel: TerminalViewModel = hiltViewModel()
                TerminalScreen(
                    viewModel = terminalViewModel,
                    onNavigateBack = {
                        // 退场期间仍可能收到点击，不能弹出已经成为当前页的聊天首页。
                        if (navController.currentBackStackEntry === entry) {
                            navController.popBackStack()
                        }
                    },
                    initCommand = terminalInitCommand,
                    onInitCommandConsumed = { terminalInitCommand = null },
                )
            }
            composable("browser") {
                val browserViewModel: com.aharou.feature.browser.presentation.BrowserViewModel = hiltViewModel()
                BrowserScreen(
                    tabPool = browserViewModel.tabPool,
                    onNavigateBack = { navController.popBackStack() }, onTakeoverAgent = { agentViewModel.stopAgent() },
                )
            }
            composable("sandbox") {
                val sandboxContext = androidx.compose.ui.platform.LocalContext.current
                // 浏览根取当前选中容器的 rootfs（容器内 `/`）：写死内置 rootfs 会让自定义镜像用户
                // 点进来只看到空目录。
                val sandboxRootVm: com.aharou.feature.sandbox.SandboxRootViewModel = hiltViewModel()
                val sandboxRoot by sandboxRootVm.rootfsDir.collectAsStateWithLifecycle()
                val sandboxVm = remember(sandboxRoot) {
                    com.aharou.feature.sandbox.FileBrowserViewModel(
                        rootPath = sandboxRoot,
                        rootLabel = "/",
                        appContext = sandboxContext.applicationContext,
                    )
                }
                com.aharou.feature.sandbox.FileBrowserScreen(
                    viewModel = sandboxVm,
                    onBack = { navController.popBackStack() },
                    onPreviewFile = { item ->
                        com.aharou.feature.sandbox.FilePreviewHolder.currentItem = item
                        navController.navigate("sandboxPreview")
                    },
                )
            }
            composable("shared") {
                val sharedContext = androidx.compose.ui.platform.LocalContext.current
                val sharedVm = remember {
                    com.aharou.feature.sandbox.FileBrowserViewModel(
                        rootPath = com.aharou.feature.agent.domain.container.ContainerInstaller
                            .sharedDirOf(sharedContext),
                        appContext = sharedContext.applicationContext,
                    )
                }
                com.aharou.feature.sandbox.FileBrowserScreen(
                    viewModel = sharedVm,
                    onBack = { navController.popBackStack() },
                    onPreviewFile = { item ->
                        com.aharou.feature.sandbox.FilePreviewHolder.currentItem = item
                        navController.navigate("sandboxPreview")
                    },
                )
            }
            composable("sandboxPreview") {
                val previewItem = com.aharou.feature.sandbox.FilePreviewHolder.currentItem
                if (previewItem == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    com.aharou.feature.sandbox.FilePreviewScreen(
                        item = previewItem,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
            composable("toolDetail") {
                val previewed = com.aharou.feature.agent.presentation.component.ToolCallPreviewHolder.current
                if (previewed == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    com.aharou.feature.agent.presentation.component.ToolCallPreviewScreen(
                        message = previewed,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
            composable("git") {
                val gitViewModel: GitViewModel = hiltViewModel()
                GitScreen(
                    viewModel = gitViewModel,
                    onNavigateToCredentials = { navController.navigate("credentials") },
                    onNavigateBack = { navController.popBackStack() },
                    onOpenFile = { path -> openFile(path, 0, false) },
                    onAnalyzeWithAi = { text -> agentViewModel.updateInputDraft(text) }
                )
            }
            composable("credentials") {
                val credentialViewModel: com.aharou.feature.credentials.presentation.CredentialViewModel = hiltViewModel()
                CredentialScreen(
                    viewModel = credentialViewModel,
                    onNavigateBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "editor?path={path}&root={root}&identity={identity}&line={line}&drawer={drawer}",
                arguments = listOf(
                    navArgument("root") { defaultValue = "" }, navArgument("identity") { defaultValue = "" },
                    navArgument("path") {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                    navArgument("line") {
                        type = NavType.IntType
                        defaultValue = 0
                    },
                    navArgument("drawer") {
                        type = NavType.BoolType
                        defaultValue = false
                    }
                )
            ) { entry ->
                val openDrawerOnBack = entry.arguments?.getBoolean("drawer") ?: false
                val root = entry.arguments?.getString("root").orEmpty()
                val identity = entry.arguments?.getString("identity").orEmpty()
                if (root.isBlank() || identity != currentEditorIdentity) { LaunchedEffect(entry) { navController.popBackStack() } } else CodeEditorScreen(
                    path = entry.arguments?.getString("path").orEmpty(),
                    workspaceRoot = root, workspaceIdentity = identity,
                    initialLine = entry.arguments?.getInt("line") ?: 0,
                    onBack = {
                        navController.popBackStack()
                        if (openDrawerOnBack && !expanded) scope.launch { drawerState.open() }
                    },
                    onAddSelectionToInput = { text ->
                        agentViewModel.attachEditorSelectionToInput(
                            entry.arguments?.getString("path").orEmpty(),
                            text
                        )
                    }
                )
            }
        }
    }

    CompositionLocalProvider(
        LocalOnboardingTargetRegistry provides onboardingRegistry,
        LocalImageViewer provides drawerImageViewerState
    ) {
    Box(modifier = Modifier.fillMaxSize()) {
    // 文件树里点开的图片走这个查看器；聊天面板自带一个，两层互不影响。
    ImageViewerHost(state = drawerImageViewerState, load = drawerImageLoad)
    if (expanded) {
        // 大屏不套 ModalNavigationDrawer：侧栏常驻在左，抽屉那套 scrim / 手势 / 锚点在这里完全用不上。
        // 侧栏只在聊天页展开：设置页自己就是「菜单 + 详情」两栏，外面再套一层会话侧栏就成了三栏。
        // 宽度走补间而不是直接增删（右侧宽度突变会闪）；时长与页面过渡取同一个值，两段动画同时收尾。
        val sidebarWidth by animateDpAsState(
            targetValue = if (currentRoute == "chat") drawerWidth() else 0.dp,
            animationSpec = tween(durationMillis = PAGE_MOTION_MS),
            label = "sidebar-width"
        )
        // 侧栏完全收起后整棵子树离开组合，要用 SaveableStateHolder 接住内部状态，否则回来 tab 和滚动位置都丢。
        val sidebarStateHolder = rememberSaveableStateHolder()
        Row(modifier = Modifier.fillMaxSize()) {
            if (sidebarWidth > 0.dp) {
                Box(
                    modifier = Modifier
                        .width(sidebarWidth)
                        .fillMaxHeight()
                        .clipToBounds()
                ) {
                    // 内容按完整宽度渲染再裁剪：收起过程中不去重排侧栏内部布局。
                    Box(
                        modifier = Modifier
                            .width(drawerWidth())
                            .fillMaxHeight()
                    ) {
                        sidebarStateHolder.SaveableStateProvider("chat-sidebar") {
                            drawerBody()
                        }
                    }
                }
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            Box(modifier = Modifier.weight(1f)) {
                navBody()
            }
        }
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            // 仅在聊天页启用手势滑出；其他页面禁止（但已打开时始终可关闭）。
            gesturesEnabled = currentRoute == "chat" || drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet(
                    drawerShape = RectangleShape,
                    drawerContainerColor = settingsPageBackground(),
                    drawerTonalElevation = 0.dp,
                    modifier = Modifier.width(drawerWidth())
                ) {
                    drawerBody()
                }
            }
        ) {
            navBody()
        }
    }

    com.aharou.feature.agent.presentation.component.PendingQuestionGlobalBanner(agentViewModel, currentRoute == "chat") { sid -> agentViewModel.selectSession(sid); navController.navigate("chat") { launchSingleTop = true } }

    // 检查更新弹窗（全局宿主：自动检测与关于页手动检查共用，覆盖所有页面）
    val updateCheckState by settingsViewModel.updateCheckState.collectAsStateWithLifecycle()
    val updateDownloadState by settingsViewModel.updateDownloadState.collectAsStateWithLifecycle()
    if (updateCheckState != UpdateCheckUiState.Idle) {
        val version = remember { settingsViewModel.currentAppVersion() }
        UpdateCheckDialog(
            state = updateCheckState,
            downloadState = updateDownloadState,
            currentVersion = version,
            onDismiss = { settingsViewModel.dismissUpdateCheck() },
            onDownload = { settingsViewModel.downloadUpdate() },
            onCancelDownload = { settingsViewModel.cancelDownload() },
            onInstall = com.aharou.feature.settings.presentation.component.rememberUpdateInstaller(settingsViewModel),
            onOpenRelease = { tag ->
                openUrl(context, githubReleaseUrl(tag))
                settingsViewModel.dismissUpdateCheck()
            }
        )
    }

    // 外部分享进来的文件：确认「预览 / 插入输入框 / 取消」后才投给聊天面板。
    // 本函数是独立 Composable，够不到 Activity 的注入字段，走 EntryPoint 取同一个单例。
    val intakeContext = LocalContext.current.applicationContext
    val intakeHolder = remember(intakeContext) {
        EntryPointAccessors.fromApplication(intakeContext, SharedIntakeEntryPoint::class.java)
            .sharedIntakeHolder()
    }
    val awaitingShareItems by intakeHolder.awaitingConfirm.collectAsStateWithLifecycle()
    if (awaitingShareItems.isNotEmpty()) {
        ShareIntakeDialog(
            items = awaitingShareItems,
            onPreview = { item ->
                openFile(item.containerPath, 0, false)
                intakeHolder.clearAwaitingConfirm()
            },
            onInsert = {
                intakeHolder.submit(awaitingShareItems)
                intakeHolder.clearAwaitingConfirm()
            },
            onDismiss = { intakeHolder.clearAwaitingConfirm() }
        )
    }

    // 首次启动引导覆层（覆盖所有路由之上，全程常驻顶层，页面切换平滑过渡绝不闪烁）。
    if (onboardingUiState.active) {
        androidx.activity.compose.BackHandler { onboardingCoordinator.skip() }
        OnboardingOverlay(
            stateHolder = onboardingStateHolder,
            coordinator = onboardingCoordinator,
            registry = onboardingRegistry,
            onNextStep = {
                val step = onboardingStateHolder.state.value.step
                when (step) {
                    OnboardingStep.OPEN_SIDEBAR -> {
                        scope.launch { drawerState.open() }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.ENTER_SETTINGS -> {
                        navController.navigate("settings")
                        scope.launch { drawerState.snapTo(DrawerValue.Closed) }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.CONFIG_PROVIDER,
                    OnboardingStep.PROVIDER_ADD,
                    OnboardingStep.PROVIDER_CONFIG_INFO,
                    OnboardingStep.PROVIDER_FETCH_MODELS,
                    OnboardingStep.OPEN_MODEL_PICKER -> onboardingCoordinator.nextStep()
                    OnboardingStep.SIMULATE_FETCH_DIALOG -> {
                        // 弹窗里的模型是演示态，不落进用户真实的服务商配置
                        navController.popBackStack()
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.SIMULATE_CHOOSE_MODEL -> {
                        val current = settingsViewModel.providers.value.firstOrNull()
                        if (current != null && current.models.isNotEmpty()) {
                            agentViewModel.setSessionProviderModel(current.id, current.effectiveModel.ifEmpty { current.models.first() })
                        }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.SEND_MESSAGE -> {
                        onboardingCoordinator.complete()
                    }
                }
            },
            onTargetClick = {
                val step = onboardingStateHolder.state.value.step
                when (step) {
                    OnboardingStep.OPEN_SIDEBAR -> {
                        scope.launch { drawerState.open() }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.ENTER_SETTINGS -> {
                        navController.navigate("settings")
                        scope.launch { drawerState.snapTo(DrawerValue.Closed) }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.CONFIG_PROVIDER,
                    OnboardingStep.PROVIDER_ADD,
                    OnboardingStep.PROVIDER_CONFIG_INFO,
                    OnboardingStep.PROVIDER_FETCH_MODELS,
                    OnboardingStep.OPEN_MODEL_PICKER -> onboardingCoordinator.nextStep()
                    OnboardingStep.SIMULATE_FETCH_DIALOG -> {
                        // 弹窗里的模型是演示态，不落进用户真实的服务商配置
                        navController.popBackStack()
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.SIMULATE_CHOOSE_MODEL -> {
                        val current = settingsViewModel.providers.value.firstOrNull()
                        if (current != null && current.models.isNotEmpty()) {
                            agentViewModel.setSessionProviderModel(current.id, current.effectiveModel.ifEmpty { current.models.first() })
                        }
                        onboardingCoordinator.nextStep()
                    }
                    OnboardingStep.SEND_MESSAGE -> {
                        onboardingCoordinator.complete()
                    }
                }
            }
        )
    }
    }
    }
}

/** 侧边栏文件页写操作失败提示（新建 / 重命名 / 删除共用）。 */
private fun toastFileOpFailed(context: android.content.Context, messageRes: Int) {
    Toast.makeText(context, context.getString(messageRes), Toast.LENGTH_SHORT).show()
}

/** 文件树里点击即在内置查看器预览的图片格式（与 sendFile 的图片判定一致）。 */
private val PREVIEWABLE_IMAGE_EXTS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

/** 文件树里点击即调系统安装器的安装包格式。 */
private val INSTALLABLE_APK_EXTS = setOf("apk", "apks", "xapk")

private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
