package com.aharou.feature.agent.presentation.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.ProviderFallbackNotice
import compose.icons.FeatherIcons
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.Play
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.X

/**
 * 会话级提示条的统一入口：供应商回退 / 断尾可继续。两排都挂在输入框上方，可同时出现。
 */
@Composable
internal fun ChatRecoveryNotices(viewModel: AIAgentViewModel) {
    val context = LocalContext.current
    val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { SessionReadState.init(context) }
    // 正在看的会话：消息一变就标成已读（写盘节流在 markRead 内部）。
    LaunchedEffect(messagesState.sessionId, messagesState.messages.lastOrNull()?.id) {
        messagesState.sessionId?.let { SessionReadState.markRead(it) }
    }
    Column {
        ChatFallbackNotice(viewModel)
        ChatContinuePrompt(viewModel)
    }
    // 多选分享层：本身是 Dialog，挂在这里只是为了拿到当前会话的消息列表。
    ChatShareSelectionHost(viewModel)
}

/**
 * 跨供应商回退提示条：显示在错误横幅同一个位置（输入框上方），可手动关掉。
 *
 * 只表达「模型换家了」，不带原始错误正文——回退原因里可能夹着服务端报文，这里给用户的是
 * 一句人话；要查细节看错误卡片或日志。
 */
@Composable
internal fun ChatFallbackNotice(viewModel: AIAgentViewModel) {
    val notice by viewModel.fallbackNotice.collectAsStateWithLifecycle()
    val latest = rememberLastNonNull(notice)
    AnimatedVisibility(
        visible = notice != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
    ) {
        latest?.let { FallbackNoticeBar(it, onDismiss = { viewModel.dismissFallbackNotice() }) }
    }
}

@Composable
private fun FallbackNoticeBar(notice: ProviderFallbackNotice, onDismiss: () -> Unit) {
    val text = if (notice.reverted) {
        stringResource(R.string.chat_fallback_reverted, notice.fromName, notice.toName)
    } else {
        stringResource(R.string.chat_fallback_switched, notice.toName)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        color = MaterialTheme.semanticColors.warningContainer,
        contentColor = MaterialTheme.semanticColors.onWarningContainer,
        shape = RoundedCornerShape(Radius.mdLarge)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                FeatherIcons.RefreshCw,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(Spacing.xs))
            val dismissLabel = stringResource(R.string.chat_fallback_dismiss)
            Icon(
                FeatherIcons.X,
                contentDescription = dismissLabel,
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .clickable(onClick = onDismiss)
                    .padding(Spacing.xs)
                    .size(14.dp)
            )
        }
    }
}

/**
 * 尾部中断的「继续」入口：上面一排提示 + 一颗胶囊按钮，点一下等价于用户发了一条「继续」。
 *
 * 只在会话空闲且尾部确实是断的时出现（判定在 [com.aharou.feature.agent.presentation.ChatRecoveryController]），
 * 新消息发出、切换会话、开始流式都会让它自己消失；用户不点也不会自动续跑。
 */
@Composable
internal fun ChatContinuePrompt(viewModel: AIAgentViewModel) {
    val tail by viewModel.resumableTail.collectAsStateWithLifecycle()
    val sessionId by viewModel.currentSessionId.collectAsStateWithLifecycle()
    val current = tail?.takeIf { it.sessionId == sessionId }
    AnimatedVisibility(
        visible = current != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically()
    ) {
        // 换提示时销毁旧点击手势，避免按下和抬起分别落在两个会话。
        key(current) {
            ContinueInterruptedRow(enabled = current != null) { current?.let(viewModel::continueInterrupted) }
        }
    }
}

@Composable
private fun ContinueInterruptedRow(enabled: Boolean, onContinue: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Icon(
            FeatherIcons.Play,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = stringResource(R.string.chat_continue_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        val continueShape = RoundedCornerShape(percent = 50)
        Surface(
            modifier = Modifier
                .clip(continueShape)
                .clickable(enabled = enabled, onClick = onContinue),
            shape = continueShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        ) {
            Text(
                text = stringResource(R.string.chat_continue_interrupted),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)
            )
        }
    }
}

/**
 * 提问待答的全局提示：用户不在「提问所属的那个聊天页」时，任何页面顶部都能看到并一键回去作答。
 *
 * 不挂在通知栏而是走页面内横幅：提问必须在界面里操作（选项 / 多选 / 自由文本），
 * 通知只负责「App 不在前台时叫醒用户」（[com.aharou.feature.agent.presentation.notification.AgentPermissionNotifier] 已有）。
 * 整块是个无指针输入的全屏 Box，除了横幅本体都不拦截触摸。
 */
@Composable
internal fun PendingQuestionGlobalBanner(
    viewModel: AIAgentViewModel,
    /** 当前是否就在聊天页：在聊天页且提问属于当前会话时，提问面板本身就是提示，不再叠一层。 */
    chatVisible: Boolean,
    onOpenSession: (String) -> Unit
) {
    val question by viewModel.pendingUserQuestion.collectAsStateWithLifecycle()
    val currentSessionId by viewModel.currentSessionId.collectAsStateWithLifecycle()
    val pending = question ?: return
    val belongsToCurrent = pending.sessionId.isBlank() || pending.sessionId == currentSessionId
    if (chatVisible && belongsToCurrent) return
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Surface(
            modifier = Modifier
                .statusBarsPadding()
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                .clip(RoundedCornerShape(Radius.mdLarge))
                .clickable(enabled = pending.sessionId.isNotBlank()) { onOpenSession(pending.sessionId) },
            color = MaterialTheme.semanticColors.infoContainer,
            contentColor = MaterialTheme.semanticColors.onInfoContainer,
            shape = RoundedCornerShape(Radius.mdLarge),
            shadowElevation = 3.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Icon(
                    FeatherIcons.MessageCircle,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = stringResource(R.string.chat_question_pending_banner),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.chat_question_pending_open),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
