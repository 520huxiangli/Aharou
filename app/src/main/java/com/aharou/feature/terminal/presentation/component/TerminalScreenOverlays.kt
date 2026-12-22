package com.aharou.feature.terminal.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.Search
import compose.icons.feathericons.X

/**
 * 终端辅助覆盖组件：工作区不一致提示条、日志搜索栏、标签重命名弹窗与关闭运行中标签确认弹窗。
 *
 * 拆成同包独立文件，避免 [TerminalScreen] 超过 1000 行上限。
 */

/** 从路径提取末级工作区名用于紧凑展示。 */
internal fun workspaceDisplayName(path: String?): String =
    path?.trimEnd('/')?.substringAfterLast('/')?.ifBlank { path }.orEmpty()

/** 当活动标签绑定的工作区与当前全局工作区不一致时展示提醒，提供一键在当前工作区开新标签。 */
@Composable
internal fun WorkspaceMismatchBanner(
    tabWorkspaceName: String,
    currentWorkspaceName: String,
    creating: Boolean,
    onOpenInCurrentWorkspace: () -> Unit,
    accentColor: Color,
    fgColor: Color,
    bgColor: Color,
    monoFont: FontFamily
) {
    Surface(color = bgColor, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(
                    R.string.terminal_workspace_mismatch_hint,
                    tabWorkspaceName,
                    currentWorkspaceName
                ),
                color = fgColor.copy(alpha = 0.85f),
                fontFamily = monoFont,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(accentColor.copy(alpha = if (creating) 0.1f else 0.22f))
                    .border(1.dp, accentColor.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .clickable(enabled = !creating, onClick = onOpenInCurrentWorkspace)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = stringResource(R.string.terminal_open_in_current_workspace),
                    color = Color.White,
                    fontFamily = monoFont,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** 终端日志搜索栏：在屏幕缓冲中检索关键字并上下定位，底部展示当前命中行预览。 */
@Composable
internal fun TerminalLogSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchLines: List<String>,
    currentIndex: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    fgColor: Color,
    accentColor: Color,
    bgColor: Color,
    monoFont: FontFamily
) {
    Surface(color = bgColor, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.md, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = FeatherIcons.Search,
                    contentDescription = null,
                    tint = fgColor.copy(alpha = 0.7f),
                    modifier = Modifier.size(15.dp)
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(32.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF2C2C2E))
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (query.isEmpty()) {
                        Text(
                            text = stringResource(R.string.terminal_search_placeholder),
                            color = fgColor.copy(alpha = 0.45f),
                            fontFamily = monoFont,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            color = Color.White,
                            fontFamily = monoFont,
                            fontSize = 12.sp
                        ),
                        cursorBrush = SolidColor(accentColor),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val countLabel = if (query.isBlank()) {
                    ""
                } else if (matchLines.isEmpty()) {
                    "0/0"
                } else {
                    "${currentIndex + 1}/${matchLines.size}"
                }
                if (countLabel.isNotEmpty()) {
                    Text(
                        text = countLabel,
                        color = fgColor.copy(alpha = 0.75f),
                        fontFamily = monoFont,
                        fontSize = 11.sp
                    )
                }
                IconButton(
                    onClick = onPrev,
                    enabled = matchLines.isNotEmpty(),
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = FeatherIcons.ChevronUp,
                        contentDescription = stringResource(R.string.terminal_search_prev),
                        tint = if (matchLines.isNotEmpty()) fgColor else fgColor.copy(alpha = 0.3f),
                        modifier = Modifier.size(15.dp)
                    )
                }
                IconButton(
                    onClick = onNext,
                    enabled = matchLines.isNotEmpty(),
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = FeatherIcons.ChevronDown,
                        contentDescription = stringResource(R.string.terminal_search_next),
                        tint = if (matchLines.isNotEmpty()) fgColor else fgColor.copy(alpha = 0.3f),
                        modifier = Modifier.size(15.dp)
                    )
                }
                IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = FeatherIcons.X,
                        contentDescription = stringResource(R.string.common_close),
                        tint = fgColor,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            val preview = matchLines.getOrNull(currentIndex)
            if (preview != null) {
                Text(
                    text = preview.trim(),
                    color = accentColor,
                    fontFamily = monoFont,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 标签长按重命名弹窗。 */
@Composable
internal fun RenameTabDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_rename_tab_title)) },
        text = {
            AppTextField(
                value = title,
                onValueChange = { title = it },
                label = stringResource(R.string.terminal_rename_tab_label),
                singleLine = true,
                colors = dialogTextFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(title.trim()) },
                enabled = title.trim().isNotEmpty()
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** 关闭仍在运行的标签前的二次确认弹窗。 */
@Composable
internal fun CloseRunningTabDialog(
    tabTitle: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_close_running_title)) },
        text = { Text(stringResource(R.string.terminal_close_running_confirm, tabTitle)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = stringResource(R.string.terminal_close_tab),
                    color = MaterialTheme.colorScheme.error
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}
