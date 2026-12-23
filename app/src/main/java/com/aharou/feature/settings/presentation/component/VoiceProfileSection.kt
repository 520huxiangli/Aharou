package com.aharou.feature.settings.presentation.component

import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import com.aharou.core.ui.rememberSafeDocumentPicker
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.feature.voice.correction.VoiceCorrectionSettings
import com.aharou.feature.voice.domain.VoiceModelState
import com.aharou.feature.voice.tts.CloudVoice
import com.aharou.feature.voice.tts.VoiceProfile
import com.aharou.feature.voice.tts.VoiceProfileState
import com.aharou.feature.voice.tts.VoiceProfileViewModel
import com.aharou.feature.voice.tts.VoiceTarget
import com.aharou.feature.voice.tts.localVoiceIdOrNull
import compose.icons.FeatherIcons
import compose.icons.feathericons.BookOpen
import compose.icons.feathericons.CheckCircle
import compose.icons.feathericons.Mic
import compose.icons.feathericons.Volume2
import compose.icons.feathericons.Zap
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 「AI 音色 / 用户音色」可选项：各自用一套音色，空着就是默认音色。
 *
 * 点开就是录制与管理的完整弹层（克隆音色 + 云端音色），所以不再单独留一行「我的音色」。
 */
@Composable
internal fun VoicePickerRow(
    target: VoiceTarget,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    val viewModel: VoiceProfileViewModel = hiltViewModel()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val aiVoice by viewModel.aiVoiceValue.collectAsStateWithLifecycle()
    val userVoice by viewModel.userVoiceValue.collectAsStateWithLifecycle()
    val cloudVoices by viewModel.cloudVoices.collectAsStateWithLifecycle()
    var showSheet by remember { mutableStateOf(false) }
    val value = if (target == VoiceTarget.USER) userVoice else aiVoice
    // 云端音色存的是 id，可读名在音色列表里；没拉过就先拉一次，失败就退回截断兼底
    LaunchedEffect(value) {
        if (value.isNotBlank() && localVoiceIdOrNull(value) == null) viewModel.refreshCloudVoices()
    }
    val display = remember(value, profiles, cloudVoices) {
        voiceDisplayName(value, profiles, cloudVoices)
    }
    SettingsRow(
        icon = FeatherIcons.Volume2,
        title = title,
        subtitle = subtitle,
        onClick = {
            viewModel.setTarget(target)
            viewModel.refresh()
            showSheet = true
        },
        trailing = {
            // 音色标识可能是整串 speech:xxx:xxx，不限宽会把左边标题挤成一字一行
            Text(
                text = display.ifBlank { stringResource(R.string.settings_voice_not_set) },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 120.dp),
            )
        },
        modifier = modifier,
    )
    if (showSheet) {
        VoiceProfileSheet(viewModel = viewModel, onDismiss = { showSheet = false })
    }
}

/**
 * 把存储里的音色值翻译成能给人看的名。
 *
 * 云端音色存的是 `speech:<名字>:<id>:<token>` 这类长串，直接展示会把整行布局撑坏，
 * 所以取中间那段名字；取不到就截断兜底。
 */
private fun voiceDisplayName(
    value: String,
    profiles: List<VoiceProfile>,
    cloudVoices: List<CloudVoice>,
): String {
    if (value.isBlank()) return ""
    localVoiceIdOrNull(value)?.let { id ->
        return profiles.firstOrNull { it.id == id }?.name ?: value
    }
    cloudVoices.firstOrNull { it.uri == value }?.let { return readableVoiceName(it) }
    val segments = value.split('/', ':')
        .map { it.trim() }
        .filter { it.isNotBlank() && it != "speech" && it != "local" }
    return segments.firstOrNull()?.take(24) ?: value.take(24)
}

/**
 * 云端音色的可读名：名字字段本身是 id，能读的名字通常写在参考文本里
 * （「这是流萤的参考音频。」），先从中拆出来，拆不到就取前面几个字。
 */
private fun readableVoiceName(voice: CloudVoice): String {
    val text = voice.referenceText.replace(Regex("\\s+"), " ").trim()
    READABLE_VOICE_NAME_RE.find(text)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
        ?.let { return it.take(24) }
    if (text.isNotBlank()) return text.take(12)
    return voice.name.take(24)
}

private val READABLE_VOICE_NAME_RE = Regex("这是(.+?)的参考音频")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiceProfileSheet(
    viewModel: VoiceProfileViewModel,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val selectedId by viewModel.selectedId.collectAsStateWithLifecycle()
    val playingId by viewModel.playingId.collectAsStateWithLifecycle()
    val uploadingId by viewModel.uploadingId.collectAsStateWithLifecycle()
    val cloudVoices by viewModel.cloudVoices.collectAsStateWithLifecycle()
    val cloudLoading by viewModel.cloudLoading.collectAsStateWithLifecycle()
    val currentVoice by viewModel.currentVoice.collectAsStateWithLifecycle()
    var cloudQuery by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { viewModel.refreshCloudVoices() }
    val modelStatus by viewModel.modelStatus.collectAsStateWithLifecycle()
    val modelState by viewModel.modelState.collectAsStateWithLifecycle()
    // 不限定 audio/*：wav、m4a、mp3、微信语音的 amr 各家 MIME 不一致，实在找不到文件更痛苦。
    val context = LocalContext.current
    val pickAudio = rememberSafeDocumentPicker(
        mimeTypes = arrayOf("*/*"),
        onUnavailable = { Toast.makeText(context, R.string.document_picker_unavailable, Toast.LENGTH_LONG).show() }
    ) { viewModel.importAudio(it) }

    var draftName by remember { mutableStateOf("") }
    var draftText by remember { mutableStateOf("") }
    val reviewKey = (state as? VoiceProfileState.Review)?.durationMs
    // 转写结果只灌一次：之后用户在输入框里改的内容不能被重组顶回原样。
    LaunchedEffect(reviewKey) {
        if (reviewKey != null) draftText = (state as? VoiceProfileState.Review)?.text.orEmpty()
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = {
            viewModel.discard()
            viewModel.clearError()
            onDismiss()
        },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.lg)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            val target by viewModel.target.collectAsStateWithLifecycle()
            Text(
                text = stringResource(
                    if (target == VoiceTarget.USER) R.string.voice_profile_sheet_title_user
                    else R.string.voice_profile_sheet_title_ai
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(
                    if (target == VoiceTarget.USER) R.string.voice_profile_sheet_desc_user
                    else R.string.voice_profile_sheet_desc_ai
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 克隆模型不在设置页的「下载全部」里（156MB，只有用克隆才需要），所以在这一屏自己管。
            val downloading = modelState as? VoiceModelState.Downloading
            val modelBusy = downloading != null || modelState is VoiceModelState.Extracting
            if (!modelStatus.ready || modelBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.voice_profile_model_title),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = when {
                                downloading != null -> stringResource(
                                    R.string.settings_voice_model_downloading,
                                    (downloading.progress * 100).toInt(),
                                )
                                modelState is VoiceModelState.Extracting ->
                                    stringResource(R.string.voice_model_extracting)
                                modelState is VoiceModelState.Failed ->
                                    stringResource(R.string.settings_voice_model_download_failed)
                                modelStatus.neverDownloaded ->
                                    stringResource(R.string.settings_voice_model_not_downloaded)
                                else -> stringResource(R.string.settings_voice_model_missing)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = viewModel::downloadModel, enabled = !modelBusy) {
                        Text(
                            stringResource(
                                if (modelBusy) R.string.settings_voice_model_downloading_short
                                else R.string.settings_voice_model_download
                            )
                        )
                    }
                }
            }

            when (val current = state) {
                VoiceProfileState.Recording -> {
                    StatusLine(stringResource(R.string.voice_profile_recording))
                    ActionRow(
                        primary = stringResource(R.string.voice_profile_stop),
                        onPrimary = viewModel::stopRecording,
                        secondary = stringResource(R.string.voice_profile_discard),
                        onSecondary = viewModel::discard,
                    )
                }
                VoiceProfileState.Transcribing -> {
                    StatusLine(stringResource(R.string.voice_profile_transcribing))
                }
                is VoiceProfileState.Review -> {
                    Text(
                        text = stringResource(R.string.voice_profile_review_title),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.voice_profile_review_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AppTextField(
                        value = draftText,
                        onValueChange = { draftText = it },
                        placeholder = stringResource(R.string.voice_profile_review_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppTextField(
                        value = draftName,
                        onValueChange = { draftName = it },
                        placeholder = stringResource(R.string.voice_profile_name_hint),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ActionRow(
                        primary = stringResource(R.string.voice_profile_save),
                        onPrimary = {
                            viewModel.save(draftName, draftText)
                            draftName = ""
                            draftText = ""
                        },
                        secondary = stringResource(R.string.voice_profile_rerecord),
                        onSecondary = {
                            draftText = ""
                            viewModel.discard()
                        },
                    )
                }
                is VoiceProfileState.Error -> {
                    Text(
                        text = stringResource(current.messageRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                VoiceProfileState.Idle -> {
                    ActionRow(
                        primary = stringResource(R.string.voice_profile_record),
                        onPrimary = viewModel::startRecording,
                        secondary = stringResource(R.string.voice_profile_import),
                        onSecondary = pickAudio,
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.voice_cloud_list_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = viewModel::refreshCloudVoices, enabled = !cloudLoading) {
                    Text(stringResource(R.string.voice_cloud_list_refresh))
                }
            }
            // 云端动辄几百个音色，不做过滤就只能一路滑到底。
            val filteredCloud = if (cloudQuery.isBlank()) {
                cloudVoices
            } else {
                cloudVoices.filter {
                    it.name.contains(cloudQuery, ignoreCase = true) ||
                        it.referenceText.contains(cloudQuery, ignoreCase = true)
                }
            }
            if (cloudVoices.isNotEmpty()) {
                AppTextField(
                    value = cloudQuery,
                    onValueChange = { cloudQuery = it },
                    placeholder = stringResource(R.string.voice_cloud_search_hint),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (filteredCloud.isEmpty()) {
                Text(
                    text = stringResource(
                        when {
                            cloudLoading -> R.string.voice_profile_syncing
                            cloudQuery.isNotBlank() -> R.string.voice_cloud_search_empty
                            else -> R.string.voice_cloud_list_empty
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                filteredCloud.forEach { cloud ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = cloud.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = cloud.referenceText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        TextButton(
                            onClick = { viewModel.selectCloudVoice(cloud) },
                            enabled = currentVoice != cloud.uri,
                        ) {
                            Text(
                                stringResource(
                                    if (currentVoice == cloud.uri) R.string.voice_profile_in_use
                                    else R.string.voice_profile_use
                                )
                            )
                        }
                    }
                }
            }

            if (profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.voice_profile_empty_list),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                profiles.forEach { profile ->
                    ProfileRow(
                        profile = profile,
                        selected = profile.id == selectedId,
                        playing = profile.id == playingId,
                        uploading = uploadingId == profile.id,
                        onSelect = { viewModel.select(profile.id) },
                        onPreview = { viewModel.preview(profile.id) },
                        onUploadCloud = { viewModel.uploadToCloud(profile.id) },
                        onDelete = { viewModel.delete(profile.id) },
                    )
                }
                if (selectedId != null) {
                    TextButton(onClick = viewModel::clearSelection) {
                        Text(stringResource(R.string.voice_profile_clear))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileRow(
    profile: VoiceProfile,
    selected: Boolean,
    playing: Boolean,
    uploading: Boolean,
    onSelect: () -> Unit,
    onPreview: () -> Unit,
    onUploadCloud: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = profile.name,
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = if (profile.cloudVoiceUri.isNotBlank()) {
                    stringResource(R.string.voice_profile_cloud_ready) + " · " + profile.referenceText
                } else {
                    profile.referenceText
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(Spacing.sm))
        if (uploading) {
            Text(
                text = stringResource(R.string.voice_profile_syncing),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (profile.cloudVoiceUri.isBlank()) {
            TextButton(onClick = onUploadCloud) {
                Text(stringResource(R.string.voice_profile_sync_cloud))
            }
        }
        TextButton(onClick = onPreview, enabled = !playing) {
            Text(stringResource(if (playing) R.string.voice_profile_previewing else R.string.voice_profile_preview))
        }
        TextButton(onClick = onSelect, enabled = !selected) {
            Text(
                stringResource(
                    if (selected) R.string.voice_profile_in_use else R.string.voice_profile_use
                )
            )
        }
        TextButton(onClick = onDelete) {
            Text(
                stringResource(R.string.voice_profile_delete),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun StatusLine(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            FeatherIcons.Mic,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(Spacing.sm))
        Text(text = text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ActionRow(
    primary: String,
    onPrimary: () -> Unit,
    secondary: String?,
    onSecondary: () -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        TextButton(onClick = onPrimary) { Text(primary) }
        if (secondary != null) {
            TextButton(onClick = onSecondary) { Text(secondary) }
        }
    }
    Spacer(Modifier.height(Spacing.xs))
}

/**
 * 「语音纠错」分组：总开关、自动应用修正、从我的修改中学习。
 *
 * 三项都直接读写 [VoiceCorrectionSettings]（DataStore `voice_correction`），不在 UI 里另存一份状态；
 * 自动应用修正依赖总开关，总开关关着时整行置灰不可点。
 */
@Composable
internal fun VoiceCorrectionGroup(modifier: Modifier = Modifier) {
    val viewModel: VoiceCorrectionViewModel = hiltViewModel()
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val autoApply by viewModel.autoApply.collectAsStateWithLifecycle()
    val learning by viewModel.learning.collectAsStateWithLifecycle()
    SettingsGroupHeader(stringResource(R.string.voice_correction_title))
    SettingsGroup(modifier = modifier) {
        SettingsRow(
            icon = FeatherIcons.CheckCircle,
            title = stringResource(R.string.voice_correction_enabled),
            trailing = {
                AppSwitch(
                    checked = enabled,
                    onCheckedChange = { viewModel.toggleEnabled() },
                )
            },
        )
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.Zap,
            title = stringResource(R.string.voice_correction_auto_apply),
            // 纠错总开关关着就不跑纠错，自动应用也就无从谈起；整行置灰，避免用户以为改了生效
            enabled = enabled,
            trailing = {
                AppSwitch(
                    checked = autoApply,
                    onCheckedChange = { viewModel.toggleAutoApply() },
                    enabled = enabled,
                )
            },
        )
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.BookOpen,
            title = stringResource(R.string.voice_correction_learning),
            trailing = {
                AppSwitch(
                    checked = learning,
                    onCheckedChange = { viewModel.toggleLearning() },
                )
            },
        )
    }
}

@HiltViewModel
internal class VoiceCorrectionViewModel @Inject constructor(
    private val settings: VoiceCorrectionSettings,
) : ViewModel() {

    val enabled: StateFlow<Boolean> = settings.enabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val autoApply: StateFlow<Boolean> = settings.autoApply
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // 与存储默认值保持一致：learning 默认是开的，先画成关会闪一下
    val learning: StateFlow<Boolean> = settings.learning
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    // 不拿界面上的 checked 当真值：界面状态一旦过期，算出来的目标值就是错的，
    // 表现就是「开关只能开、关不掉」。统一读存储真值再取反。
    fun toggleEnabled() {
        viewModelScope.launch { settings.setEnabled(!settings.isEnabled()) }
    }

    fun toggleAutoApply() {
        viewModelScope.launch { settings.setAutoApply(!settings.isAutoApply()) }
    }

    fun toggleLearning() {
        viewModelScope.launch { settings.setLearning(!settings.isLearning()) }
    }
}
