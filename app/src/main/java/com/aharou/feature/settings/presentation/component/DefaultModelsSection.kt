package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.agent.domain.ocr.TessdataState
import com.aharou.feature.agent.domain.ocr.TessdataStatus
import com.aharou.feature.voice.domain.VoiceModelState
import com.aharou.feature.voice.domain.VoiceModelStatus
import com.aharou.feature.voice.tts.VoiceTarget
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import com.aharou.feature.settings.data.local.ModelSheetCollapseStore
import com.aharou.feature.settings.data.remote.ModelTestResult
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ModelScene
import com.aharou.feature.settings.domain.model.SceneBindingIssue
import com.aharou.feature.settings.domain.model.SceneResolution
import com.aharou.feature.settings.presentation.ModelSceneViewModel
import com.aharou.feature.settings.data.local.CustomModelMetadataStore
import com.aharou.feature.settings.domain.model.mergeModelMetadata
import com.aharou.feature.settings.domain.model.modelMetadataKey
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.Camera
import compose.icons.feathericons.Download
import compose.icons.feathericons.Eye
import compose.icons.feathericons.Image
import compose.icons.feathericons.Minimize2
import compose.icons.feathericons.Mic
import compose.icons.feathericons.Type
import compose.icons.feathericons.Volume2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 默认模型二级页：集中管理应用中的默认/特定用途模型设置（如识图模型、压缩模型）。
 */
@Composable
internal fun DefaultModelsSection(
    providers: List<AIProviderConfig>,
    visionProviderId: String,
    visionModel: String,
    compactionProviderId: String,
    compactionModel: String,
    titleProviderId: String,
    titleModel: String,
    imageGenProviderId: String,
    imageGenModel: String,
    voiceSttProviderId: String,
    voiceSttModel: String,
    voiceTtsProviderId: String,
    voiceTtsModel: String,
    voiceTtsVoice: String,
    autoReadAloud: Boolean = false,
    onAutoReadAloudChange: (Boolean) -> Unit = {},
    onToggleAutoReadAloud: () -> Unit = {},
    voiceWakeEnabled: Boolean = false,
    onToggleVoiceWake: () -> Unit = {},
    ocrForTextOnlyModels: Boolean = true,
    onToggleOcrForTextOnlyModels: () -> Unit = {},
    voiceModelStatus: VoiceModelStatus,
    voiceModelState: VoiceModelState = VoiceModelState.Idle,
    onDownloadVoiceModel: () -> Unit = {},
    tessdataStatus: TessdataStatus,
    tessdataState: TessdataState = TessdataState.Idle,
    onDownloadTessdata: () -> Unit = {},
    modelMetadata: Map<String, ModelMetadata>,
    onLoadMetadata: () -> Unit,
    onSelectVisionModel: (providerId: String, model: String) -> Unit,
    onClearVisionModel: () -> Unit,
    onSelectCompactionModel: (providerId: String, model: String) -> Unit,
    onClearCompactionModel: () -> Unit,
    onSelectTitleModel: (providerId: String, model: String) -> Unit,
    onClearTitleModel: () -> Unit,
    onSelectImageGenModel: (providerId: String, model: String) -> Unit,
    onClearImageGenModel: () -> Unit,
    onSelectVoiceModel: (providerId: String, model: String) -> Unit,
    onClearVoiceModel: () -> Unit,
    onSelectVoiceTtsModel: (providerId: String, model: String) -> Unit,
    onChangeVoiceTtsVoice: (String) -> Unit,
    onClearVoiceTtsModel: () -> Unit,
    /** 各场景「实际生效的模型」只读视图；默认自取，调用方无需传。 */
    sceneViewModel: ModelSceneViewModel = hiltViewModel(),
) {
    val sceneResolutions by sceneViewModel.resolutions.collectAsStateWithLifecycle()
    var showVisionSheet by remember { mutableStateOf(false) }
    var showCompactionSheet by remember { mutableStateOf(false) }
    var showTitleSheet by remember { mutableStateOf(false) }
    var showImageGenSheet by remember { mutableStateOf(false) }
    var showVoiceSttSheet by remember { mutableStateOf(false) }
    var showVoiceTtsSheet by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { onLoadMetadata() }

    val visionValue = if (visionProviderId.isBlank() || visionModel.isBlank()) {
        stringResource(R.string.settings_vision_follow_chat)
    } else {
        visionModel
    }

    val compactionValue = if (compactionProviderId.isBlank() || compactionModel.isBlank()) {
        stringResource(R.string.settings_compaction_follow_chat)
    } else {
        compactionModel
    }

    val titleValue = if (titleProviderId.isBlank() || titleModel.isBlank()) {
        stringResource(R.string.settings_title_follow_chat)
    } else {
        titleModel
    }

    val imageGenValue = if (imageGenProviderId.isBlank() || imageGenModel.isBlank()) {
        stringResource(R.string.settings_image_gen_unconfigured)
    } else {
        imageGenModel
    }

    val voiceSttValue = if (voiceSttProviderId.isBlank() || voiceSttModel.isBlank()) {
        stringResource(R.string.settings_voice_local_fallback)
    } else {
        voiceSttModel
    }

    val voiceTtsValue = if (voiceTtsProviderId.isBlank() || voiceTtsModel.isBlank()) {
        stringResource(R.string.settings_voice_tts_unconfigured)
    } else {
        voiceTtsModel
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        ModelCatalogRefreshRow()
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Image,
                title = stringResource(R.string.settings_vision_model),
                subtitle = sceneBindingHint(sceneResolutions[ModelScene.VISION]),
                onClick = { showVisionSheet = true },
                trailing = {
                    Text(
                        text = visionValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Minimize2,
                title = stringResource(R.string.settings_compaction_model),
                subtitle = sceneBindingHint(sceneResolutions[ModelScene.COMPACTION]),
                onClick = { showCompactionSheet = true },
                trailing = {
                    Text(
                        text = compactionValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Type,
                title = stringResource(R.string.settings_title_model),
                subtitle = sceneBindingHint(sceneResolutions[ModelScene.TITLE]),
                onClick = { showTitleSheet = true },
                trailing = {
                    Text(
                        text = titleValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Camera,
                title = stringResource(R.string.settings_image_gen_model),
                subtitle = sceneBindingHint(sceneResolutions[ModelScene.IMAGE_GEN]),
                onClick = { showImageGenSheet = true },
                trailing = {
                    Text(
                        text = imageGenValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Mic,
                title = stringResource(R.string.settings_voice_stt_model),
                onClick = { showVoiceSttSheet = true },
                trailing = {
                    Text(
                        text = voiceSttValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Volume2,
                title = stringResource(R.string.settings_voice_tts_model),
                onClick = { showVoiceTtsSheet = true },
                trailing = {
                    Text(
                        text = voiceTtsValue,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(2f)
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Eye,
                title = stringResource(R.string.settings_ocr_auto),
                subtitle = stringResource(R.string.settings_ocr_auto_desc),
                onClick = onToggleOcrForTextOnlyModels,
                trailing = {
                    AppSwitch(
                        checked = ocrForTextOnlyModels,
                        onCheckedChange = { onToggleOcrForTextOnlyModels() }
                    )
                }
            )
            SettingsDivider()
            val tessdataDownloading = tessdataState as? TessdataState.Downloading
            val tessdataProblem = when {
                tessdataStatus.ready -> null
                // 从未下载过（而不是下载残了）：用不上 OCR 的人本来就不该有这份包
                tessdataStatus.neverDownloaded -> stringResource(R.string.settings_ocr_pack_not_downloaded)
                else -> {
                    val missing = stringResource(R.string.settings_ocr_pack_missing)
                    val mismatch = stringResource(R.string.settings_ocr_pack_size_mismatch)
                    tessdataStatus.files.filter { !it.ok }
                        .joinToString("、") { f -> "${f.name}：" + if (f.actual == null) missing else mismatch }
                }
            }
            SettingsRow(
                icon = FeatherIcons.Download,
                title = stringResource(R.string.settings_ocr_pack_title),
                subtitle = when {
                    tessdataDownloading != null -> stringResource(
                        R.string.settings_ocr_pack_downloading,
                        (tessdataDownloading.progress * 100).toInt()
                    )
                    tessdataState is TessdataState.Failed -> stringResource(R.string.settings_ocr_pack_failed)
                    tessdataProblem != null -> tessdataProblem
                    else -> stringResource(R.string.settings_ocr_pack_ready)
                },
                onClick = onDownloadTessdata,
                trailing = {
                    Text(
                        text = if (tessdataDownloading != null) stringResource(R.string.settings_ocr_pack_downloading_short)
                        else stringResource(R.string.settings_ocr_pack_download),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Volume2,
                title = stringResource(R.string.settings_voice_auto_read),
                subtitle = stringResource(R.string.settings_voice_auto_read_desc),
                onClick = onToggleAutoReadAloud,
                trailing = {
                    AppSwitch(
                        checked = autoReadAloud,
                        // 不信界面上的 checked：界面状态一旦过期，按它算出来的目标值就是错的，
                        // 表现就是「开关只能开、关不掉」。统一走「读存储真值再取反」。
                        onCheckedChange = { onToggleAutoReadAloud() }
                    )
                }
            )
            SettingsDivider()
            VoicePickerRow(
                target = VoiceTarget.AI,
                title = stringResource(R.string.settings_voice_ai_title),
                subtitle = stringResource(R.string.settings_voice_ai_desc),
            )
            SettingsDivider()
            VoicePickerRow(
                target = VoiceTarget.USER,
                title = stringResource(R.string.settings_voice_user_title),
                subtitle = stringResource(R.string.settings_voice_user_desc),
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Mic,
                title = stringResource(R.string.voice_wake_title),
                subtitle = stringResource(R.string.voice_wake_summary),
                onClick = onToggleVoiceWake,
                trailing = {
                    AppSwitch(
                        checked = voiceWakeEnabled,
                        // 同自动朗读：不拿界面上的 checked 当真值，统一读存储再取反，
                        // 否则界面状态一过期就会「只能开、关不掉」。
                        onCheckedChange = { onToggleVoiceWake() }
                    )
                }
            )
            SettingsDivider()
            val voiceState = voiceModelState
            val voiceDownloading = voiceState as? VoiceModelState.Downloading
            val voiceBusy = voiceDownloading != null || voiceState is VoiceModelState.Extracting
            val voiceModelProblem = when {
                voiceModelStatus.ready -> null
                // 从未下载过（而不是下载残了），给「点右边下载」的提示，别一上来就报一堆文件缺失
                voiceModelStatus.neverDownloaded -> stringResource(R.string.settings_voice_model_not_downloaded)
                else -> {
                    val missing = stringResource(R.string.settings_voice_model_missing)
                    val mismatch = stringResource(R.string.settings_voice_model_size_mismatch)
                    voiceModelStatus.files.filter { !it.ok }
                        .joinToString("、") { f -> "${f.name}：" + if (f.actual == null) missing else mismatch }
                }
            }
            SettingsRow(
                icon = FeatherIcons.Mic,
                title = stringResource(R.string.settings_voice_model_title),
                subtitle = when {
                    voiceDownloading != null -> stringResource(
                        R.string.settings_voice_model_downloading,
                        (voiceDownloading.progress * 100).toInt()
                    )
                    voiceState is VoiceModelState.Extracting -> stringResource(R.string.voice_model_extracting)
                    voiceState is VoiceModelState.Failed -> stringResource(R.string.settings_voice_model_download_failed)
                    voiceModelProblem != null -> voiceModelProblem
                    else -> stringResource(R.string.settings_voice_model_ready)
                },
                onClick = onDownloadVoiceModel,
                trailing = {
                    Text(
                        text = if (voiceBusy) stringResource(R.string.settings_voice_model_downloading_short)
                        else stringResource(R.string.settings_voice_model_download),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                }
            )
        }
        VoiceCorrectionGroup()
    }

    if (showVisionSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_vision_model),
            noModelsText = stringResource(R.string.vision_no_models),
            providers = providers,
            currentProviderId = visionProviderId,
            currentModel = visionModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectVisionModel(pid, model)
                showVisionSheet = false
            },
            onClear = {
                onClearVisionModel()
                showVisionSheet = false
            },
            onDismiss = { showVisionSheet = false }
        )
    }

    if (showCompactionSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_compaction_model),
            noModelsText = stringResource(R.string.compaction_no_models),
            providers = providers,
            currentProviderId = compactionProviderId,
            currentModel = compactionModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectCompactionModel(pid, model)
                showCompactionSheet = false
            },
            onClear = {
                onClearCompactionModel()
                showCompactionSheet = false
            },
            onDismiss = { showCompactionSheet = false }
        )
    }

    if (showTitleSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_title_model),
            noModelsText = stringResource(R.string.title_no_models),
            providers = providers,
            currentProviderId = titleProviderId,
            currentModel = titleModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectTitleModel(pid, model)
                showTitleSheet = false
            },
            onClear = {
                onClearTitleModel()
                showTitleSheet = false
            },
            onDismiss = { showTitleSheet = false }
        )
    }

    if (showImageGenSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_image_gen_model),
            noModelsText = stringResource(R.string.image_gen_no_models),
            providers = providers,
            currentProviderId = imageGenProviderId,
            currentModel = imageGenModel,
            modelMetadata = modelMetadata,
            onSelect = { pid, model ->
                onSelectImageGenModel(pid, model)
                showImageGenSheet = false
            },
            onClear = {
                onClearImageGenModel()
                showImageGenSheet = false
            },
            onDismiss = { showImageGenSheet = false }
        )
    }

    if (showVoiceSttSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_voice_stt_model),
            noModelsText = stringResource(R.string.voice_no_models),
            providers = providers,
            currentProviderId = voiceSttProviderId,
            currentModel = voiceSttModel,
            modelMetadata = modelMetadata,
            modelFilter = ::isSpeechModel,
            onSelect = { pid, model ->
                onSelectVoiceModel(pid, model)
                showVoiceSttSheet = false
            },
            onClear = {
                onClearVoiceModel()
                showVoiceSttSheet = false
            },
            onDismiss = { showVoiceSttSheet = false }
        )
    }

    if (showVoiceTtsSheet) {
        ModelSelectionSheet(
            title = stringResource(R.string.settings_voice_tts_model),
            noModelsText = stringResource(R.string.voice_tts_no_models),
            providers = providers,
            currentProviderId = voiceTtsProviderId,
            currentModel = voiceTtsModel,
            modelMetadata = modelMetadata,
            modelFilter = ::isSpeechModel,
            voiceField = VoiceFieldState(
                value = voiceTtsVoice,
                onValueChange = onChangeVoiceTtsVoice,
                placeholder = stringResource(R.string.settings_voice_tts_voice_hint)
            ),
            onSelect = { pid, model ->
                onSelectVoiceTtsModel(pid, model)
                showVoiceTtsSheet = false
            },
            onClear = {
                onClearVoiceTtsModel()
                showVoiceTtsSheet = false
            },
            onDismiss = { showVoiceTtsSheet = false }
        )
    }
}

/**
 * 合成音色输入框的状态。音色名各家格式不同（`alloy` / `longxiaochun` /
 * `FunAudioLLM/CosyVoice2-0.5B:alex`），无法用统一枚举，故纯文本输入、原样透传。
 */
internal data class VoiceFieldState(
    val value: String,
    val onValueChange: (String) -> Unit,
    val placeholder: String
)

/** OpenAI 兼容合成接口的常见音色名，给成快捷选项；其他供应商需自行填自己的音色标识。 */
private val TtsVoicePresets = listOf("alloy", "echo", "fable", "onyx", "nova", "shimmer")

/**
 * 场景绑定失效时的行内提示：让用户看到「已绑定但实际会回退」，而不是被行尾的
 * 「跟随聊天模型」误导。未绑定（NOT_CONFIGURED）不提示——行尾文案已经说清了。
 */
@Composable
private fun sceneBindingHint(resolution: SceneResolution?): String? = when {
    resolution is SceneResolution.Inherited &&
        resolution.issue != null && resolution.issue != SceneBindingIssue.NOT_CONFIGURED ->
        stringResource(R.string.settings_scene_binding_fallback)
    resolution is SceneResolution.Unavailable &&
        resolution.issue != SceneBindingIssue.NOT_CONFIGURED ->
        stringResource(R.string.settings_scene_binding_no_fallback)
    else -> null
}

/**
 * 模型选择弹层里单行的测试进度：跑着转圈，完成后就地显示结果摘要。
 */
private sealed interface ModelTestRowState {
    data object Testing : ModelTestRowState
    data class Done(val result: ModelTestResult) : ModelTestRowState
}

/**
 * 模型选择弹窗：风格与拉取模型弹窗保持一致（iOS 胶囊搜索框、提供商分组卡片、能力 Tag）。
 * 识图模型、压缩模型与主页聊天模型共用此组件，仅文案不同；右上角「重置」清除专用模型配置（回退跟随聊天模型），主页场景传 null 不显示。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ModelSelectionSheet(
    title: String,
    noModelsText: String,
    providers: List<AIProviderConfig>,
    currentProviderId: String,
    currentModel: String,
    modelMetadata: Map<String, ModelMetadata>,
    onSelect: (providerId: String, model: String) -> Unit,
    onClear: (() -> Unit)?,
    onDismiss: () -> Unit,
    /** 模型名过滤：语音模型等专用场景用它把不相关的模型挡在外面。 */
    modelFilter: ((String) -> Boolean)? = null,
    /** 非空时在列表上方插一个音色输入框（仅语音合成用）。 */
    voiceField: VoiceFieldState? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val collapseStore = remember { ModelSheetCollapseStore(context.applicationContext) }
    // 自定义图标存在自定义元数据里，与自动解析的元数据合并后才能显示；
    // 名称固定用原始模型名：别名会把不同模型显示成同一个名字，也盖住模型名里的计费/用途标注。
    val customMetadataStore = remember { CustomModelMetadataStore(context.applicationContext) }
    var customMetadata by remember { mutableStateOf<Map<String, ModelMetadata>>(emptyMap()) }
    LaunchedEffect(Unit) { customMetadata = customMetadataStore.all() }
    var searchQuery by remember { mutableStateOf("") }
    var collapsedProviderIds by remember { mutableStateOf(collapseStore.collapsedProviderIds()) }

    val modelTester = rememberModelTester()
    // 行内测试状态只活在弹层里（按 providerId + 模型名）；弹层离场时 rememberCoroutineScope 一并取消在途请求。
    val testStates = remember { mutableStateMapOf<Pair<String, String>, ModelTestRowState>() }
    val testScope = rememberCoroutineScope()

    fun startTest(provider: AIProviderConfig, model: String) {
        val key = provider.id to model
        // 同一行连点不重复发请求，不然两个请求回来会把结果互相覆盖。
        if (testStates[key] is ModelTestRowState.Testing) return
        testStates[key] = ModelTestRowState.Testing
        testScope.launch {
            val result = try {
                modelTester(provider, model)
            } catch (cancelled: CancellationException) {
                // 弹层关闭就是在途请求的取消信号，别当成测试失败写回行内状态。
                throw cancelled
            } catch (error: Exception) {
                ModelTestResult(success = false, latencyMs = 0, message = error.message.orEmpty())
            }
            testStates[key] = ModelTestRowState.Done(result)
        }
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = true,
        containerColor = settingsPageBackground()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.lg)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                onClear?.let { onClear ->
                    Text(
                        text = stringResource(R.string.common_reset),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { onClear() }
                    )
                }
            }

            ModelSearchField(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                placeholder = stringResource(R.string.provider_filter_models_hint)
            )

            voiceField?.let { field ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_voice_tts_voice),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.width(64.dp)
                        )
                        AppTextField(
                            value = field.value,
                            onValueChange = field.onValueChange,
                            placeholder = field.placeholder,
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    // 只列 OpenAI 兼容接口的音色名：点一下填进上面的输入框。
                    // 国内供应商（CosyVoice 等）音色标识完全不同，仍以手填为准，故不做成枚举下拉。
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 64.dp),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
                    ) {
                        TtsVoicePresets.forEach { name ->
                            FilterChip(
                                selected = field.value.trim().equals(name, ignoreCase = true),
                                onClick = { field.onValueChange(name) },
                                label = { Text(name, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.settings_voice_tts_voice_presets_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 64.dp)
                    )
                }
            }

            val activeProviders = providers.filter { it.isEnabled && it.models.isNotEmpty() }
            // 过滤后的可选项：过滤为空时视为该 provider 无可用模型，不展示它的分组
            fun visibleModels(provider: AIProviderConfig): List<String> =
                provider.models.filter {
                    (modelFilter == null || modelFilter(it)) &&
                        (searchQuery.isBlank() || it.contains(searchQuery, ignoreCase = true))
                }
            val hasAnyVisible = activeProviders.any { visibleModels(it).isNotEmpty() }
            if (!hasAnyVisible) {
                SettingsGroup {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 360.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = noModelsText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(Spacing.lg)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 360.dp, max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    activeProviders.forEach { provider ->
                        val filteredModels = visibleModels(provider)
                        if (filteredModels.isNotEmpty()) {
                            // 搜索时强制展开，否则用折叠状态：用户搜到名字却看不到结果会很困惑。
                            val expanded = searchQuery.isNotBlank() || provider.id !in collapsedProviderIds
                            item(key = "header_${provider.id}") {
                                CollapsibleGroupHeader(
                                    text = "${provider.name} (${filteredModels.size})",
                                    expanded = expanded,
                                    onToggle = {
                                        val updated = if (provider.id in collapsedProviderIds) {
                                            collapsedProviderIds - provider.id
                                        } else {
                                            collapsedProviderIds + provider.id
                                        }
                                        collapsedProviderIds = updated
                                        collapseStore.save(updated)
                                    }
                                )
                            }
                            if (expanded) {
                                item(key = "card_${provider.id}") {
                                    SettingsGroup {
                                        filteredModels.forEachIndexed { index, model ->
                                            if (index > 0) {
                                                SettingsDivider()
                                            }
                                            ModelSelectionRow(
                                                model = model,
                                                // 别名没动过（等于系统原名或未设置）就显示模型名称；改过才显示别名。
                                                alias = customMetadata[modelMetadataKey(provider.id, model)]?.let { meta ->
                                                    val isCustom = meta.customName
                                                        ?: (meta.displayName.isNotBlank() && meta.displayName != model)
                                                    meta.displayName.takeIf { isCustom && it.isNotBlank() }
                                                },
                                                selected = provider.id == currentProviderId && model == currentModel,
                                                metadata = mergeModelMetadata(
                                                    model,
                                                    modelMetadata[modelMetadataKey(provider.id, model)],
                                                    customMetadata[modelMetadataKey(provider.id, model)]
                                                ),
                                                testState = testStates[provider.id to model],
                                                onTest = { startTest(provider, model) },
                                                onClick = { onSelect(provider.id, model) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSelectionRow(
    model: String,
    alias: String?,
    selected: Boolean,
    metadata: ModelMetadata?,
    testState: ModelTestRowState?,
    onTest: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val testing = testState is ModelTestRowState.Testing
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = Spacing.sm, horizontal = Spacing.lg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ModelLogoIcon(modelName = model, customIcon = metadata?.customIcon, size = 20.dp)
        Spacer(Modifier.width(Spacing.md))
        Column(modifier = Modifier.weight(1f)) {
            // 行尾让给了「测试」，没有位置再放小勾：选中态改成主色 + 加粗，仍能一眼认出当前选的是哪个。
            // 设了自定义名（别名）就显示它；没设就显示原始模型名。
            Text(
                text = alias ?: model,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            ModelMetadataTags(metadata)
            (testState as? ModelTestRowState.Done)?.let { done ->
                Spacer(Modifier.height(2.dp))
                ModelTestResultLine(result = done.result)
            }
        }
        Spacer(Modifier.width(Spacing.sm))
        TextButton(
            onClick = onTest,
            enabled = !testing,
            contentPadding = PaddingValues(horizontal = Spacing.xs, vertical = 0.dp),
            modifier = Modifier.height(32.dp)
        ) {
            if (testing) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    text = stringResource(R.string.provider_test),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ModelMetadataTags(metadata: ModelMetadata?) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (metadata != null) {
            if (metadata.supportsVision) {
                ModelTag(text = "Image", isHighlight = true)
            }
            if (metadata.supportsTools) {
                ModelTag(text = "Tools")
            }
            val input = metadata.inputTokens?.takeIf { it > 0 } ?: metadata.contextTokens.takeIf { it > 0 }
            if (input != null) {
                ModelTag(text = formatTokenLimit(input), icon = FeatherIcons.ArrowUp)
            }
            metadata.outputTokens?.takeIf { it > 0 }?.let { output ->
                ModelTag(text = formatTokenLimit(output), icon = FeatherIcons.ArrowDown)
            }
        }
    }
}

@Composable
private fun ModelTag(
    text: String,
    isHighlight: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    val backgroundColor = if (isHighlight) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = if (isHighlight) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        color = backgroundColor,
        shape = RoundedCornerShape(50),
        modifier = Modifier.padding(end = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = textColor
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = textColor
            )
        }
    }
}

private fun formatTokenLimit(tokens: Int): String =
    when {
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> "${tokens / 1_000_000.0}".trimDecimal() + "M"
        tokens >= 1_000 && tokens % 1_000 == 0 -> "${tokens / 1_000}K"
        tokens >= 1_000 -> "${tokens / 1_000.0}".trimDecimal() + "K"
        else -> tokens.toString()
    }

/**
 * 判断模型名是否属于「语音模型」（语音转文字 / 文字转语音）。
 *
 * 供应商的 `/v1/models` 返回的是自家全部模型，其中绝大多数是对话模型，而语音模型没有统一的能力字段
 * 可供筛选——这里按业界常见的命名约定做关键词匹配。匹配不到时用户仍可在供应商里手动添加模型名。
 */
internal fun isSpeechModel(model: String): Boolean {
    val name = model.lowercase()
    return SPEECH_MODEL_KEYWORDS.any { name.contains(it) }
}

private val SPEECH_MODEL_KEYWORDS = listOf(
    // 语音转文字
    "whisper", "transcrib", "sensevoice", "paraformer", "funasr",
    "speech-to-text", "stt", "asr", "-speech", "speech-", "audio-transcri",
    // 文字转语音
    "tts", "text-to-speech", "cosyvoice", "sovits", "fish-speech", "fishaudio",
    "chattts", "moss-ttsd", "index-tts", "f5-tts", "kokoro",
    // 语音对话类
    "voice-", "-voice", "realtime-audio", "audio-preview",
)
