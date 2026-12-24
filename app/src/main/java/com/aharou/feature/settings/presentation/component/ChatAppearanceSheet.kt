package com.aharou.feature.settings.presentation.component

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.colorFromHsl
import com.aharou.core.theme.colorToHsl
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.agent.data.repository.ChatAppearance
import com.aharou.feature.agent.presentation.component.LocalChatAppearance
import com.aharou.feature.agent.presentation.component.chatAssistantBubbleColor
import com.aharou.feature.agent.presentation.component.chatAssistantBubbleTextColor
import com.aharou.feature.agent.presentation.component.chatMessageDensity
import com.aharou.feature.agent.presentation.component.chatUserBubbleColor
import com.aharou.feature.agent.presentation.component.chatUserBubbleTextColor
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Context
import android.net.Uri
import kotlin.math.roundToInt

/**
 * 聊天气泡外观：我的气泡与助手气泡分开设，默认都跟随皮肤。
 *
 * 助手气泡默认关闭——对话区本来是扁平文档流，助手正文直接铺在页面上，
 * 打开才给它套一层药丸，和用户消息对称。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatAppearanceSheet(
    current: ChatAppearance,
    onDismiss: () -> Unit,
    onSave: suspend (ChatAppearance) -> String?
) {
    // MaterialTheme 只能在 Composable 上下文读，先取出来再交给 remember。
    val skinUserBubble = MaterialTheme.colorScheme.primaryContainer
    val skinAssistantBubble = MaterialTheme.colorScheme.surfaceVariant
    val initialUser = remember(current.userBubbleColor, skinUserBubble) {
        colorToHsl(current.userBubbleColor?.let { Color(it) } ?: skinUserBubble)
    }
    val initialAssistant = remember(current.assistantBubbleColor, skinAssistantBubble) {
        colorToHsl(current.assistantBubbleColor?.let { Color(it) } ?: skinAssistantBubble)
    }

    var userFollows by remember { mutableStateOf(current.userBubbleFollowsSkin) }
    var userHue by remember { mutableFloatStateOf(initialUser.first) }
    var userSaturation by remember { mutableFloatStateOf(initialUser.second) }
    var userLightness by remember { mutableFloatStateOf(initialUser.third) }
    var userAlpha by remember { mutableFloatStateOf(current.userBubbleAlpha) }

    var assistantEnabled by remember { mutableStateOf(current.assistantBubbleEnabled) }
    var assistantFollows by remember { mutableStateOf(current.assistantBubbleFollowsSkin) }
    var assistantHue by remember { mutableFloatStateOf(initialAssistant.first) }
    var assistantSaturation by remember { mutableFloatStateOf(initialAssistant.second) }
    var assistantLightness by remember { mutableFloatStateOf(initialAssistant.third) }
    var assistantAlpha by remember { mutableFloatStateOf(current.assistantBubbleAlpha) }

    var fontScalePercent by remember(current.fontScalePercent) { mutableIntStateOf(current.fontScalePercent) }
    var compactMessages by remember(current.compactMessages) { mutableStateOf(current.compactMessages) }
    var cornerDp by remember { mutableFloatStateOf(current.bubbleCornerDp.toFloat()) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bgPath by remember { mutableStateOf(current.backgroundImagePath) }
    var bgBlur by remember { mutableFloatStateOf(current.backgroundBlurDp.toFloat()) }
    var bgDim by remember { mutableFloatStateOf(current.backgroundDim) }
    var pendingImage by remember { mutableStateOf<Uri?>(null) }
    var saving by remember { mutableStateOf(false) }
    val hasBackground = pendingImage != null || bgPath != null
    val bgPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) pendingImage = uri
    }

    val userColor = colorFromHsl(userHue, userSaturation, userLightness)
    val assistantColor = colorFromHsl(assistantHue, assistantSaturation, assistantLightness)
    val draft = current.copy(
        fontScalePercent = fontScalePercent,
        compactMessages = compactMessages,
        userBubbleFollowsSkin = userFollows,
        userBubbleColor = userColor.toArgb().toLong() and 0xFFFFFFFFL,
        userBubbleAlpha = userAlpha,
        assistantBubbleEnabled = assistantEnabled,
        assistantBubbleFollowsSkin = assistantFollows,
        assistantBubbleColor = assistantColor.toArgb().toLong() and 0xFFFFFFFFL,
        assistantBubbleAlpha = assistantAlpha,
        bubbleCornerDp = cornerDp.roundToInt(),
        backgroundImagePath = bgPath,
        backgroundBlurDp = bgBlur.roundToInt(),
        backgroundDim = bgDim
    )

    AdaptiveModalBottomSheet(onDismissRequest = { if (!saving) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.chat_appearance_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            val fontLabel = stringResource(R.string.editor_font_size)
            val fontValue = stringResource(R.string.settings_percent_value, fontScalePercent)
            val range = ChatAppearance.FONT_SCALE_RANGE
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$fontLabel · $fontValue",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        enabled = !saving && fontScalePercent != ChatAppearance.DEFAULT_FONT_SCALE_PERCENT,
                        onClick = { fontScalePercent = ChatAppearance.DEFAULT_FONT_SCALE_PERCENT }
                    ) { Text(stringResource(R.string.common_reset)) }
                }
                Slider(
                    value = fontScalePercent.toFloat(),
                    onValueChange = { fontScalePercent = it.roundToInt() },
                    valueRange = range.first.toFloat()..range.last.toFloat(),
                    enabled = !saving,
                    modifier = Modifier.semantics {
                        contentDescription = fontLabel
                        stateDescription = fontValue
                    }
                )
            }
            CompositionLocalProvider(
                LocalChatAppearance provides draft,
                LocalDensity provides chatMessageDensity(fontScalePercent)
            ) {
                BubblePreview()
            }
            AppearanceSwitchRow(
                label = stringResource(R.string.chat_compact_messages),
                checked = compactMessages,
                onCheckedChange = { compactMessages = it }
            )

            SectionTitle(stringResource(R.string.chat_appearance_user))
            AppearanceSwitchRow(
                checked = userFollows,
                onCheckedChange = { userFollows = it }
            )
            if (!userFollows) {
                HslSliders(
                    label = stringResource(R.string.chat_appearance_user),
                    hue = userHue,
                    saturation = userSaturation,
                    lightness = userLightness,
                    onHueChange = { userHue = it },
                    onSaturationChange = { userSaturation = it },
                    onLightnessChange = { userLightness = it }
                )
                AlphaSlider(value = userAlpha, onValueChange = { userAlpha = it })
            }

            SectionTitle(stringResource(R.string.chat_appearance_assistant))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.chat_appearance_assistant_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(Spacing.sm))
                AppSwitch(checked = assistantEnabled, onCheckedChange = { assistantEnabled = it })
            }
            if (assistantEnabled) {
                AppearanceSwitchRow(
                    checked = assistantFollows,
                    onCheckedChange = { assistantFollows = it }
                )
                if (!assistantFollows) {
                    HslSliders(
                        label = stringResource(R.string.chat_appearance_assistant),
                        hue = assistantHue,
                        saturation = assistantSaturation,
                        lightness = assistantLightness,
                        onHueChange = { assistantHue = it },
                        onSaturationChange = { assistantSaturation = it },
                        onLightnessChange = { assistantLightness = it }
                    )
                    AlphaSlider(value = assistantAlpha, onValueChange = { assistantAlpha = it })
                }
            }

            SectionTitle(stringResource(R.string.chat_appearance_corner) + " · ${draft.bubbleCornerDp}dp")
            Slider(value = cornerDp, onValueChange = { cornerDp = it }, valueRange = 0f..28f)

            SectionTitle(stringResource(R.string.chat_background_title))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(enabled = !saving, onClick = {
                    bgPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }) {
                    Text(
                        stringResource(
                            if (!hasBackground) R.string.chat_background_pick else R.string.chat_background_change
                        )
                    )
                }
                if (hasBackground) {
                    TextButton(enabled = !saving, onClick = { pendingImage = null; bgPath = null }) {
                        Text(stringResource(R.string.chat_background_clear))
                    }
                }
            }
            if (hasBackground) {
                // 模糊靠 RenderEffect，只有 Android 12+ 才有；低版本会忽略，只靠压暗
                Text(
                    text = "${stringResource(R.string.chat_background_blur)} · ${bgBlur.roundToInt()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(value = bgBlur, onValueChange = { bgBlur = it }, valueRange = 0f..25f)
                Text(
                    text = "${stringResource(R.string.chat_background_dim)} · ${(bgDim * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(value = bgDim, onValueChange = { bgDim = it }, valueRange = 0f..0.8f)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(enabled = !saving, onClick = onDismiss) {
                    Text(stringResource(R.string.skin_editor_cancel))
                }
                TextButton(enabled = !saving, onClick = {
                    if (saving) return@TextButton
                    saving = true
                    val next = draft
                    scope.launch {
                        var stagedPath: String? = null
                        try {
                            val path = pendingImage?.let { saveChatBackground(context, it).also { saved -> stagedPath = saved } } ?: next.backgroundImagePath
                            val previous = onSave(next.copy(backgroundImagePath = path))
                            if (previous != null && previous != path && previous.matches(Regex("bg_[0-9]+\\.img"))) {
                                withContext(Dispatchers.IO) { runCatching { File(backgroundDir(context), previous).delete() } }
                            }
                            onDismiss()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            stagedPath?.let { File(backgroundDir(context), it).delete() }
                            throw e
                        } catch (_: Exception) {
                            stagedPath?.let { File(backgroundDir(context), it).delete() }
                            android.widget.Toast.makeText(context, R.string.editor_save_failed, android.widget.Toast.LENGTH_LONG).show()
                        } finally {
                            saving = false
                        }
                    }
                }) {
                    Text(
                        text = stringResource(R.string.skin_editor_save),
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun AppearanceSwitchRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String = stringResource(R.string.chat_appearance_follow_skin)
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        AppSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AlphaSlider(value: Float, onValueChange: (Float) -> Unit) {
    Column {
        Text(
            text = "${stringResource(R.string.chat_appearance_opacity)} · ${
                (value * 100).roundToInt()
            }%",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(value = value, onValueChange = onValueChange, valueRange = 0.2f..1f)
    }
}

@Composable
private fun BubblePreview() {
    val appearance = LocalChatAppearance.current
    val horizontal = if (appearance.compactMessages) Spacing.sm else Spacing.md
    val vertical = if (appearance.compactMessages) Spacing.xs else Spacing.sm
    val shape = RoundedCornerShape(appearance.bubbleCornerDp.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(vertical)
    ) {
        val bubble = appearance.assistantBubbleEnabled
        Text(
            text = stringResource(R.string.chat_role_assistant) + " · " + stringResource(R.string.common_preview),
            style = MaterialTheme.typography.bodyMedium,
            color = if (bubble) chatAssistantBubbleTextColor() else MaterialTheme.colorScheme.onSurface,
            modifier = if (bubble) Modifier.clip(shape).background(chatAssistantBubbleColor())
                .padding(horizontal = horizontal, vertical = vertical) else Modifier
        )
        Text(
            text = stringResource(R.string.chat_appearance_user),
            style = MaterialTheme.typography.bodyMedium,
            color = chatUserBubbleTextColor(),
            modifier = Modifier.align(Alignment.End)
                .clip(shape)
                .background(chatUserBubbleColor())
                .padding(horizontal = horizontal, vertical = vertical)
        )
    }
}

/** 背景图存放目录：放 filesDir 下，卸载 App 就跟着清掉。 */
private fun backgroundDir(context: Context): File =
    File(context.filesDir, "aharou/chat_bg").apply { mkdirs() }

/**
 * 把选中的图复制进私有目录。
 *
 * 不存 content:// URI：读权限是临时的，重启或清缓存后大概率失效，背景会变空白。
 */
private suspend fun saveChatBackground(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val target = File.createTempFile("bg_", ".img", backgroundDir(context))
    try {
        checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            target.outputStream().use { output -> check(input.copyTo(output) > 0) }
        }
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(target.path, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0)
        target.name
    } catch (e: Exception) {
        target.delete()
        throw e
    }
}
