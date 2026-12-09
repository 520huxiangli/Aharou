package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.aharou.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.hasVisibleContent
import compose.icons.FeatherIcons
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Edit2
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Share2
import compose.icons.feathericons.Trash2
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageActionsBottomSheet(
    message: AgentUIMessage,
    onDismiss: () -> Unit,
    onEditClick: () -> Unit,
    onCopyClick: () -> Unit,
    onDeleteClick: () -> Unit,
    /** 重新生成：仅助手回答（有正文）提供，生成新版本而不覆盖当前回答。 */
    onRegenerateClick: (() -> Unit)? = null,
    /** 从此处新建分支：以该消息（含）之前的历史另起会话。隐身会话不提供，传 null 即隐藏该项。 */
    onForkClick: (() -> Unit)? = null,
    /** 分享为图片时一并渲染的消息（默认只分享当前这条）；未来的多选入口把选中的几条传进来。 */
    shareMessages: List<AgentUIMessage> = listOf(message)
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val ownerView = LocalView.current
    val compositionContext = rememberCompositionContext()
    val darkTheme = isSystemInDarkTheme()
    val scope = rememberCoroutineScope()
    var sharingImage by remember { mutableStateOf(false) }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Spacing.lg)
        ) {
            Text(
                text = stringResource(R.string.chat_more_options),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)
            )

            Spacer(modifier = Modifier.height(Spacing.xs))

            // 编辑消息
            MessageActionItem(
                icon = FeatherIcons.Edit2,
                title = stringResource(R.string.chat_action_edit),
                onClick = {
                    onDismiss()
                    onEditClick()
                }
            )

            // 复制文本：纯图片消息没有文字可复制，隐藏该项
            if (message.content.hasVisibleContent()) {
                MessageActionItem(
                    icon = FeatherIcons.Copy,
                    title = stringResource(R.string.chat_action_copy),
                    onClick = {
                        onDismiss()
                        onCopyClick()
                    }
                )
            }

            // 从此处新建分支：复制这条消息（含）之前的历史到新会话，原会话保持不变
            if (onForkClick != null) {
                MessageActionItem(
                    icon = FeatherIcons.GitBranch,
                    title = stringResource(R.string.chat_action_fork),
                    onClick = {
                        onDismiss()
                        onForkClick()
                    }
                )
            }

            // 重新生成：旧回答保留成变体，气泡下方用 ‹ n/N › 切换
            if (onRegenerateClick != null && message.role == MessageRole.ASSISTANT &&
                message.content.hasVisibleContent()
            ) {
                MessageActionItem(
                    icon = FeatherIcons.RefreshCw,
                    title = stringResource(R.string.chat_action_regenerate),
                    onClick = {
                        onDismiss()
                        onRegenerateClick()
                    }
                )
            }

            // 分享为图片：把消息渲染成长图并交给系统分享。渲染期间留在页内，别提前 dismiss，
            // 否则组合被销毁、协程跟着取消，图片就出不来。
            if (message.content.hasVisibleContent()) {
                MessageActionItem(
                    icon = FeatherIcons.Share2,
                    title = stringResource(R.string.chat_action_share_image),
                    onClick = {
                        if (sharingImage) return@MessageActionItem
                        sharingImage = true
                        scope.launch {
                            ChatShareImage.share(context, ownerView, compositionContext, darkTheme, shareMessages)
                            onDismiss()
                        }
                    }
                )
            }

            // 选择多条一起分享：打开选择层，勾选后统一渲染成长图。
            MessageActionItem(
                icon = FeatherIcons.Share2,
                title = stringResource(R.string.chat_share_select_title),
                onClick = {
                    onDismiss()
                    ChatShareSelectionBus.request()
                }
            )

            // 删除消息
            MessageActionItem(
                icon = FeatherIcons.Trash2,
                title = stringResource(R.string.chat_action_delete),
                isDestructive = true,
                onClick = {
                    onDismiss()
                    onDeleteClick()
                }
            )
        }
    }
}

@Composable
private fun MessageActionItem(
    icon: ImageVector,
    title: String,
    isDestructive: Boolean = false,
    onClick: () -> Unit
) {
    val color = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = color,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(Spacing.md))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = color
        )
    }
}
