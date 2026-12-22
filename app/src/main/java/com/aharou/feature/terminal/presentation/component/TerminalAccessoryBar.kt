package com.aharou.feature.terminal.presentation.component

import android.content.ClipboardManager
import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.R
import com.aharou.feature.terminal.domain.TerminalTab
import com.aharou.feature.terminal.presentation.TerminalViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.Clipboard
import kotlinx.coroutines.delay

/** 方向键长按重复节奏：按下后延迟多久开始连续发送，以及每次发送的间隔。 */
private const val KEY_REPEAT_INITIAL_DELAY_MS = 350L
private const val KEY_REPEAT_INTERVAL_MS = 50L

/**
 * 终端辅助触控键栏：独立拆文件控制 [TerminalScreen] 行数在 1000 行以内。
 * 支持按实时 IME 可见态切换软键盘、快捷粘贴、一键回底、CTRL/ALT 修饰键与方向键长按连发。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun KeyboardAccessoryBar(
    viewModel: TerminalViewModel,
    tabs: List<TerminalTab>,
    activeTabId: String?,
    imeVisible: Boolean,
    accessoryBg: Color,
    accButtonBg: Color,
    accentBlue: Color,
    terminalGreen: Color,
    monoFont: FontFamily,
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val keyboard = LocalSoftwareKeyboardController.current

    // 依据实时 IME 高度判断展开/收起，解决 TerminalView 持焦点但软键盘已被返回键收起时连点无效的问题。
    fun toggleKeyboard() {
        val v = tabs.firstOrNull { it.id == activeTabId }?.view ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (imeVisible) {
            keyboard?.hide()
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        } else {
            v.requestFocus()
            keyboard?.show()
            imm?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun pasteClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isNotEmpty()) viewModel.write(text)
    }

    fun scrollToBottom() {
        val v = tabs.firstOrNull { it.id == activeTabId }?.view ?: return
        v.topRow = 0
        v.onScreenUpdated()
        v.invalidate()
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(accessoryBg),
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(scrollState)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AccChip("⌨", active = imeVisible, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { toggleKeyboard() }
            AccIconChip(
                icon = FeatherIcons.Clipboard,
                contentDescription = stringResource(R.string.terminal_paste),
                accButtonBg = accButtonBg,
                terminalGreen = terminalGreen,
                onClick = ::pasteClipboard
            )
            AccIconChip(
                icon = FeatherIcons.ArrowDown,
                contentDescription = stringResource(R.string.terminal_scroll_to_bottom),
                accButtonBg = accButtonBg,
                terminalGreen = terminalGreen,
                onClick = ::scrollToBottom
            )
            AccChip("ESC", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\u001b") }
            AccChip("TAB", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\t") }
            AccChip("⏎", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.writeBytes(0x0D) }
            AccChip("CTRL", active = viewModel.modifiers.ctrl, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) {
                viewModel.modifiers.ctrl = !viewModel.modifiers.ctrl
            }
            AccChip("ALT", active = viewModel.modifiers.alt, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) {
                viewModel.modifiers.alt = !viewModel.modifiers.alt
            }
            AccChip("↑", repeatOnHold = true, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\u001b[A") }
            AccChip("↓", repeatOnHold = true, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\u001b[B") }
            AccChip("←", repeatOnHold = true, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\u001b[D") }
            AccChip("→", repeatOnHold = true, accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\u001b[C") }
            AccChip("C-c", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.writeBytes(0x03) }
            AccChip("C-d", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.writeBytes(0x04) }
            AccChip("C-z", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.writeBytes(0x1A) }
            AccChip("C-l", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.writeBytes(0x0C) }
            AccChip("|", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("|") }
            AccChip("~", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("~") }
            AccChip("/", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("/") }
            AccChip("-", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("-") }
            AccChip("_", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("_") }
            AccChip(">", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write(">") }
            AccChip(":", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write(":") }
            AccChip("$", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("$") }
            AccChip("\"", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("\"") }
            AccChip("'", accButtonBg = accButtonBg, accentBlue = accentBlue, terminalGreen = terminalGreen, monoFont = monoFont) { viewModel.write("'") }
        }
    }
}

/** 辅助键栏图标胶囊（粘贴、回底等高频动作），高度与 [AccChip] 对齐为 34dp。 */
@Composable
private fun AccIconChip(
    icon: ImageVector,
    contentDescription: String,
    accButtonBg: Color,
    terminalGreen: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .width(36.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(accButtonBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = terminalGreen,
            modifier = Modifier.size(15.dp),
        )
    }
}

/** 原版 风格按键胶囊（34dp 高度提升触控热区）。 */
@Composable
private fun AccChip(
    label: String,
    active: Boolean = false,
    repeatOnHold: Boolean = false,
    accButtonBg: Color,
    accentBlue: Color,
    terminalGreen: Color,
    monoFont: FontFamily,
    onClick: () -> Unit,
) {
    val bg = if (active) accentBlue else accButtonBg
    val fg = if (active) Color.White else terminalGreen

    var pressed by remember { mutableStateOf(false) }
    var sentRepeated by remember { mutableStateOf(false) }

    LaunchedEffect(pressed) {
        if (!pressed) return@LaunchedEffect
        sentRepeated = false
        delay(KEY_REPEAT_INITIAL_DELAY_MS)
        while (pressed) {
            onClick()
            sentRepeated = true
            delay(KEY_REPEAT_INTERVAL_MS)
        }
    }

    Box(
        modifier = Modifier
            .height(34.dp)
            .widthChip(label)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .then(
                if (repeatOnHold) {
                    Modifier.pointerInput(onClick) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            pressed = true
                            waitForUpOrCancellation()
                            pressed = false
                            if (!sentRepeated) onClick()
                        }
                    }
                } else {
                    Modifier.clickable(onClick = onClick)
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontFamily = monoFont,
            fontSize = 12.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
    }
}

/** 单字符按键给固定宽度，多字符按键自适应。 */
private fun Modifier.widthChip(label: String): Modifier =
    if (label.length <= 1) this.width(36.dp) else this
