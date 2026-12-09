package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.hasVisibleContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * 「多选消息 → 分享成长图」的入口总线。
 *
 * 入口在消息长按菜单里，展示层挂在聊天页的恢复提示里（[ChatRecoveryNotices]）。
 * 用一个极小的单例状态而不是穿过 ViewModel：这两个点分属不同的组合树，为了一个开关
 * 往 AIAgentViewModel 里加状态会牵动它的行数门禁，收益不成比例。
 */
internal object ChatShareSelectionBus {
    val open = MutableStateFlow(false)

    fun request() {
        open.value = true
    }

    fun dismiss() {
        open.value = false
    }
}

/** 挂在聊天页：总线一开就弹出多选层；会话切换或消息列表变化时由调用方自然重算。 */
@Composable
internal fun ChatShareSelectionHost(viewModel: AIAgentViewModel) {
    val open by ChatShareSelectionBus.open.collectAsStateWithLifecycle()
    if (!open) return
    val state by viewModel.messagesState.collectAsStateWithLifecycle()
    ChatShareSelectionDialog(
        messages = state.messages,
        onDismiss = { ChatShareSelectionBus.dismiss() },
    )
}

@Composable
private fun ChatShareSelectionDialog(
    messages: List<AgentUIMessage>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val ownerView = LocalView.current
    val compositionContext = rememberCompositionContext()
    val darkTheme = isSystemInDarkTheme()
    val scope = rememberCoroutineScope()
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var sharing by remember { mutableStateOf(false) }

    // 只有真的有内容的消息值得发出去：纯工具行、压缩锚点这类分享出去没有意义。
    val selectable = remember(messages) { messages.filter { it.content.hasVisibleContent() } }
    val selectedMessages = selectable.filter { it.id in selectedIds }

    Dialog(
        onDismissRequest = { if (!sharing) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.chat_share_select_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.chat_share_select_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { if (!sharing) onDismiss() }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }

                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(selectable, key = { it.id }) { message ->
                        val checked = message.id in selectedIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = checked,
                                    onValueChange = { on ->
                                        selectedIds = if (on) selectedIds + message.id else selectedIds - message.id
                                    },
                                )
                                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Column(Modifier.padding(start = Spacing.md)) {
                                Text(
                                    text = roleLabel(message),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = message.content.take(160),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.chat_share_select_count, selectedMessages.size),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(
                        enabled = selectedMessages.isNotEmpty() && !sharing,
                        onClick = {
                            if (sharing) return@TextButton
                            sharing = true
                            scope.launch {
                                ChatShareImage.share(
                                    context = context,
                                    ownerView = ownerView,
                                    compositionContext = compositionContext,
                                    darkTheme = darkTheme,
                                    messages = selectedMessages,
                                )
                                sharing = false
                                onDismiss()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.chat_share_select_confirm))
                    }
                }
            }
        }
    }
}

@Composable
private fun roleLabel(message: AgentUIMessage): String = when (message.role) {
    com.aharou.feature.agent.presentation.MessageRole.USER ->
        stringResource(R.string.chat_role_user)
    com.aharou.feature.agent.presentation.MessageRole.ASSISTANT ->
        stringResource(R.string.chat_role_assistant)
    else -> stringResource(R.string.chat_role_tool)
}
