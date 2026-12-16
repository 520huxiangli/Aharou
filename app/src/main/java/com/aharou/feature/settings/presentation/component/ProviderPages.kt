package com.aharou.feature.settings.presentation.component

import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.SwipeToDeleteRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import android.content.ClipData
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.aharou.core.ui.AppSwitch
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import com.aharou.core.util.PanelScriptImporter
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.delay
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.FloatingTabBar
import com.aharou.core.ui.FloatingTabItem
import com.aharou.feature.settings.data.local.CustomModelMetadataStore
import com.aharou.feature.settings.data.local.ProviderPreset
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.KeyRotationStrategy
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.MAX_KEY_WEIGHT
import com.aharou.feature.settings.domain.model.ProviderKey
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.data.repository.ProxyConfig
import com.aharou.feature.settings.domain.model.ProxyType
import com.aharou.feature.settings.domain.model.mergeModelMetadata
import com.aharou.feature.settings.domain.model.modelMetadataKey
import com.aharou.feature.settings.domain.model.sanitized
import com.aharou.feature.settings.presentation.FetchState
import com.aharou.feature.settings.presentation.SettingsViewModel
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.aharou.core.ui.ExpandableChevronIcon
import compose.icons.FeatherIcons
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.Check
import compose.icons.feathericons.CheckSquare
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.ChevronUp
import android.content.Intent
import android.widget.Toast
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.DownloadCloud
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Minus
import compose.icons.feathericons.Play
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Upload
import compose.icons.feathericons.X
import com.aharou.feature.agent.presentation.component.AdaptiveCardView
import com.aharou.feature.settings.domain.model.ProviderDashboardResult
import com.aharou.feature.settings.domain.model.ProviderDashboardState
import androidx.compose.ui.res.stringResource
import com.aharou.R
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthLoginState
import com.aharou.feature.auth.domain.ProviderOAuthKind
import com.aharou.feature.auth.domain.ProviderOAuthService
import com.aharou.feature.auth.domain.isOpenRouterLogin
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderProxyPage(
    config: ProxyConfig,
    testState: SettingsViewModel.ProxyTestUiState,
    onBack: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSetType: (ProxyType) -> Unit,
    onSetHost: (String) -> Unit,
    onSetPort: (Int) -> Unit,
    onSetUsername: (String) -> Unit,
    onSetPassword: (String) -> Unit,
    onTestProxy: (String) -> Unit
) {
    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.proxy_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        ProxySection(
            config = config,
            testState = testState,
            onTestProxy = onTestProxy,
            onSetEnabled = onSetEnabled,
            onSetType = onSetType,
            onSetHost = onSetHost,
            onSetPort = onSetPort,
            onSetUsername = onSetUsername,
            onSetPassword = onSetPassword,
            onSetNoProxy = {},
            showNoProxy = false,
            modifier = Modifier.padding(padding)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderTypeSelectionSheet(
    selected: ProviderType,
    onSelected: (ProviderType) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.xl)
        ) {
            Text(
                text = stringResource(R.string.provider_section_type),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(bottom = Spacing.md)
            )
            ProviderType.entries.forEach { providerType ->
                val isSelected = providerType == selected
                Surface(
                    onClick = {
                        onDismiss()
                        onSelected(providerType)
                    },
                    color = Color.Transparent
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = providerTypeLabel(providerType),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.weight(1f)
                        )
                        if (isSelected) {
                            Icon(
                                imageVector = FeatherIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 供应商编辑页的「登录账号」分区：凭据方式切换（API Key / OAuth）、按登录方式发起授权、
 * 已登录账号展示与退出、需要重新登录、客户端密钥自备。
 *
 * 状态全部来自 [ProviderOAuthService] 与仓库，不在本地记「已登录」之类的开关；
 * 切换回 API Key 时只改 `credential_type`，加密凭据与账号标签原样保留，方便随时切回 OAuth。
 */
@Composable
internal fun ProviderOAuthGroup(
    providerId: String,
    providerType: ProviderType,
    ensureProviderSaved: () -> AIProviderConfig,
    viewModel: ProviderOAuthViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(providerId, providerType) { viewModel.bind(providerId, providerType) }

    val loginState = state.loginState
    val failure = loginState as? OAuthLoginState.Failure

    SettingsGroupHeader(text = stringResource(R.string.provider_oauth_sign_in))
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.provider_api_key),
            onClick = { viewModel.selectMode(ProviderCredentialType.API_KEY) },
            trailing = { if (state.mode == ProviderCredentialType.API_KEY) OAuthSelectedMark() }
        )
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.provider_oauth_sign_in),
            subtitle = state.accountLabel?.takeIf { it.isNotBlank() }
                ?.let { stringResource(R.string.provider_oauth_account_label, it) },
            onClick = { viewModel.selectMode(ProviderCredentialType.OAUTH) },
            trailing = { if (state.mode == ProviderCredentialType.OAUTH) OAuthSelectedMark() }
        )
    }
    if (state.mode != ProviderCredentialType.OAUTH) return

    if (state.busy) {
        SettingsGroup {
            OAuthProgressRow(state = loginState, onCancel = viewModel::cancelLogin)
        }
        return
    }

    if (state.connected && !state.needsReauth) {
        SettingsGroup {
            SettingsRow(
                title = stringResource(
                    R.string.provider_oauth_account_label,
                    state.accountLabel ?: state.kind?.let(::oauthKindLabel)
                        ?: stringResource(R.string.provider_oauth_sign_in)
                ),
                subtitle = state.kind?.let(::oauthKindLabel),
                trailing = {
                    TextButton(onClick = viewModel::signOut) {
                        Text(
                            text = stringResource(R.string.provider_oauth_sign_out),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            )
        }
        return
    }

    if (state.needsReauth) {
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.provider_oauth_reauth_required),
                subtitle = state.accountLabel?.takeIf { it.isNotBlank() }
                    ?.let { stringResource(R.string.provider_oauth_account_label, it) },
                trailing = {
                    TextButton(onClick = viewModel::signOut) {
                        Text(
                            text = stringResource(R.string.provider_oauth_sign_out),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            )
        }
    } else {
        SettingsGroup {
            state.kinds.forEachIndexed { index, kind ->
                if (index > 0) SettingsDivider()
                SettingsRow(
                    title = oauthKindLabel(kind),
                    subtitle = kind.suggestedBaseUrl,
                    onClick = { viewModel.selectKind(kind) },
                    trailing = { if (kind == state.selectedKind) OAuthSelectedMark() }
                )
            }
        }
    }

    val kind = state.selectedKind
    if (kind?.requiresClientSecret == true) {
        var secretVisible by remember(kind) { mutableStateOf(false) }
        SettingsGroup {
            ProviderTextFieldRow(
                label = stringResource(R.string.provider_oauth_client_secret),
                value = state.clientSecretDraft,
                onValueChange = viewModel::setClientSecret,
                visualTransformation = if (secretVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailing = {
                    Icon(
                        imageVector = if (secretVisible) FeatherIcons.EyeOff else FeatherIcons.Eye,
                        contentDescription = stringResource(
                            if (secretVisible) R.string.provider_hide_api_key else R.string.provider_show_api_key
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(24.dp)
                            .clickable { secretVisible = !secretVisible }
                            .padding(2.dp)
                    )
                }
            )
            Text(
                text = stringResource(R.string.provider_oauth_client_secret_hint),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.clientSecretMissing) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.semanticColors.subtleText
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
            )
        }
    }

    if (failure != null) {
        Text(
            text = oauthErrorText(failure),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
        )
    }

    Button(
        onClick = { viewModel.startLogin(ensureProviderSaved) },
        enabled = state.canStartLogin,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs)
    ) {
        Text(stringResource(R.string.provider_oauth_sign_in))
    }
}

@Composable
private fun OAuthSelectedMark() {
    Icon(
        imageVector = FeatherIcons.Check,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(18.dp)
    )
}

/** 登录中的进度卡片：设备码流程额外展示用户码与授权地址。 */
@Composable
private fun OAuthProgressRow(state: OAuthLoginState, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.md)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = stringResource(R.string.provider_oauth_sign_in),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.common_cancel))
            }
        }
        val awaiting = state as? OAuthLoginState.AwaitingBrowser ?: return
        awaiting.userCode?.let { code ->
            Text(
                text = code,
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = Spacing.sm)
            )
        }
        awaiting.verificationUri?.let { uri ->
            Text(
                text = uri,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.subtleText,
                modifier = Modifier.padding(top = Spacing.xs)
            )
        }
    }
}

/** 失败原因按错误码映射到既有文案；无法细分的类型带上服务端细节，便于自查。 */
@Composable
private fun oauthErrorText(failure: OAuthLoginState.Failure): String = when (failure.code) {
    OAuthErrorCode.PORT_UNAVAILABLE -> stringResource(R.string.provider_oauth_port_busy)
    OAuthErrorCode.CANCELLED -> stringResource(R.string.provider_oauth_cancelled)
    OAuthErrorCode.MISSING_CLIENT_SECRET -> stringResource(R.string.provider_oauth_client_secret_hint)
    OAuthErrorCode.NEEDS_REAUTH -> stringResource(R.string.provider_oauth_reauth_required)
    OAuthErrorCode.NOT_SUPPORTED -> if (failure.detail == "OpenRouter") {
        stringResource(R.string.provider_oauth_login_failed, "OpenRouter: ${stringResource(R.string.provider_add)}")
    } else stringResource(R.string.provider_oauth_login_failed, failure.detail ?: failure.code.name)
    else -> stringResource(R.string.provider_oauth_login_failed, failure.detail ?: failure.code.name)
}

private fun oauthKindLabel(kind: ProviderOAuthKind): String = when (kind) {
    ProviderOAuthKind.CLAUDE -> "Claude"
    ProviderOAuthKind.OPENAI_CODEX -> "OpenAI Codex"
    ProviderOAuthKind.GEMINI -> "Gemini"
    ProviderOAuthKind.XAI -> "xAI"
    ProviderOAuthKind.KIMI -> "Kimi"
    ProviderOAuthKind.GITHUB_COPILOT -> "GitHub Copilot"
    ProviderOAuthKind.OPENROUTER -> "OpenRouter"
    ProviderOAuthKind.ANTIGRAVITY -> "Antigravity"
}

@HiltViewModel
class ProviderOAuthViewModel @Inject constructor(
    private val service: ProviderOAuthService,
    private val repository: AIProviderRepository
) : ViewModel() {

    data class UiState(
        val providerId: String = "",
        val providerType: ProviderType = ProviderType.OPENAI,
        /** 界面上的凭据方式（用户意图）；真实 credential_type 以仓库为准。 */
        val mode: ProviderCredentialType = ProviderCredentialType.API_KEY,
        val loginState: OAuthLoginState = OAuthLoginState.Idle,
        val kinds: List<ProviderOAuthKind> = emptyList(),
        val selectedKind: ProviderOAuthKind? = null,
        val connected: Boolean = false,
        val needsReauth: Boolean = false,
        val accountLabel: String? = null,
        val kind: ProviderOAuthKind? = null,
        val clientSecretDraft: String = "",
        val clientSecretConfigured: Boolean = false
    ) {
        val busy: Boolean
            get() = loginState is OAuthLoginState.AwaitingBrowser ||
                loginState is OAuthLoginState.Completing

        val clientSecretMissing: Boolean
            get() = selectedKind?.requiresClientSecret == true && !clientSecretConfigured

        val canStartLogin: Boolean
            get() = selectedKind != null && !busy && !clientSecretMissing
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var observeJob: Job? = null
    private var refreshJob: Job? = null
    private var modeJob: Job? = null
    private var boundKey: String? = null
    private var modeInitialized = false

    fun bind(providerId: String, providerType: ProviderType) {
        val key = "$providerId|${providerType.name}"
        if (boundKey != key) {
            boundKey = key
            modeInitialized = false
            observeJob?.cancel()
            _state.value = UiState(providerId = providerId, providerType = providerType)
            observeJob = viewModelScope.launch {
                service.observe(providerId).collect { login ->
                    _state.update { it.copy(loginState = login) }
                    if (login is OAuthLoginState.Success || login is OAuthLoginState.Failure) refresh()
                }
            }
        }
        refresh()
    }

    private fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val current = _state.value
            val providerId = current.providerId
            if (providerId.isEmpty()) return@launch
            val status = service.status(providerId)
            val kinds = service.descriptors().filter { it.providerType == current.providerType }
            val config = repository.getProviderById(providerId)
            val latest = _state.value
            if (latest.providerId != providerId || latest.providerType != current.providerType) return@launch
            val apiKeyLogin = config?.isOpenRouterLogin == true && current.providerType == ProviderType.OPENAI
            val activeKind = if (apiKeyLogin) ProviderOAuthKind.OPENROUTER else status.kind?.takeIf { it in kinds }
            val selected = activeKind ?: latest.selectedKind?.takeIf { it in kinds } ?: kinds.firstOrNull()
            val mode = when {
                modeInitialized -> latest.mode
                apiKeyLogin -> ProviderCredentialType.OAUTH
                else -> config?.credentialType ?: ProviderCredentialType.API_KEY
            }
            modeInitialized = true
            _state.update {
                it.copy(
                    mode = mode,
                    connected = activeKind != null && (status.connected || apiKeyLogin),
                    needsReauth = status.needsReauth && activeKind != null,
                    accountLabel = status.accountLabel
                        ?: config?.oauthAccountLabel?.takeIf { it.isNotBlank() },
                    kind = activeKind,
                    kinds = kinds,
                    selectedKind = selected,
                    clientSecretConfigured = selected?.let(service::clientSecretConfigured) ?: false,
                    clientSecretDraft = if (selected == it.selectedKind) it.clientSecretDraft else ""
                )
            }
        }
    }

    /**
     * 切换凭据方式。切回 API Key 只改类型、不清加密凭据与账号标签；
     * 切回 OAuth 时若本地仍有凭据，直接恢复为可用状态，无需重新登录。
     */
    fun selectMode(mode: ProviderCredentialType) {
        modeInitialized = true
        _state.update { it.copy(mode = mode) }
        val providerId = _state.value.providerId
        if (providerId.isEmpty()) return
        val previous = modeJob
        modeJob = viewModelScope.launch {
            previous?.join()
            service.switchCredentialType(providerId, mode)
            if (_state.value.providerId == providerId) refresh()
        }
    }

    fun selectKind(kind: ProviderOAuthKind) {
        _state.update {
            it.copy(
                mode = ProviderCredentialType.OAUTH,
                selectedKind = kind,
                clientSecretDraft = "",
                clientSecretConfigured = service.clientSecretConfigured(kind)
            )
        }
    }

    fun setClientSecret(secret: String) {
        val kind = _state.value.selectedKind ?: return
        service.setClientSecret(kind, secret)
        _state.update {
            it.copy(
                clientSecretDraft = secret,
                clientSecretConfigured = service.clientSecretConfigured(kind)
            )
        }
    }

    /** 未落库的新供应商先存一行，否则 OAuth 服务找不到可写入凭据的供应商。 */
    fun startLogin(ensureProviderSaved: () -> AIProviderConfig) {
        val snapshot = _state.value
        val kind = snapshot.selectedKind ?: return
        if (!snapshot.canStartLogin) return
        val form = ensureProviderSaved()
        if (form.id != snapshot.providerId || form.type != kind.providerType) return
        viewModelScope.launch {
            try {
                modeJob?.join()
                val stored = repository.getProviderById(form.id)
                val current = _state.value
                if (current.providerId != form.id || current.mode != ProviderCredentialType.OAUTH || current.selectedKind != kind) return@launch
                if (kind == ProviderOAuthKind.OPENROUTER && listOfNotNull(form, stored).any {
                        it.apiKey.isNotBlank() || it.oauthCredentialsCipher.isNotEmpty() || it.apiKeys.isNotEmpty()
                    }) {
                    _state.update { it.copy(loginState = OAuthLoginState.Failure(OAuthErrorCode.NOT_SUPPORTED, "OpenRouter")) }
                    return@launch
                }
                if (stored == null || stored.type != form.type) repository.saveProvider(form)
                if (_state.value.providerId != form.id || _state.value.mode != ProviderCredentialType.OAUTH) return@launch
                service.startLogin(snapshot.providerId, kind)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (_state.value.providerId == form.id) {
                    _state.update { it.copy(loginState = OAuthLoginState.Failure(OAuthErrorCode.INTERNAL, null)) }
                }
            }
        }
    }

    fun cancelLogin() {
        val providerId = _state.value.providerId
        if (providerId.isNotEmpty()) service.cancelLogin(providerId)
    }

    fun signOut() {
        val providerId = _state.value.providerId
        if (providerId.isEmpty()) return
        viewModelScope.launch {
            service.signOut(providerId)
            if (_state.value.providerId != providerId) return@launch
            _state.update { it.copy(mode = ProviderCredentialType.OAUTH) }
            refresh()
        }
    }
}
