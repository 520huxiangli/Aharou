package com.aharou.feature.plugin.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.presentation.AgentUIState
import com.aharou.feature.agent.presentation.component.ChatSessionRow
import com.aharou.feature.plugin.domain.session.ExternalSessionGroup
import com.aharou.feature.plugin.domain.session.ExternalSessionSummary
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.settings.presentation.component.SettingsEmptyState
import com.aharou.feature.settings.presentation.component.SettingsRow
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.RefreshCw

private const val REFRESH_ERROR_ITEM_KEY = "external-session-refresh-error"

/**
 * 插件外部会话分组的折叠状态：只记「用户主动折叠的组」，默认全部展开，
 * 与工作区文件夹的行为保持一致。
 */
@Stable
class ExternalSessionListState internal constructor(initialCollapsed: Set<String>) {

    var collapsedGroupIds by mutableStateOf(initialCollapsed)
        private set

    fun isExpanded(groupId: String): Boolean = groupId !in collapsedGroupIds

    fun toggle(groupId: String) {
        collapsedGroupIds = if (groupId in collapsedGroupIds) {
            collapsedGroupIds - groupId
        } else {
            collapsedGroupIds + groupId
        }
    }
}

@Composable
fun rememberExternalSessionListState(): ExternalSessionListState = rememberSaveable(
    saver = listSaver<ExternalSessionListState, String>(
        save = { it.collapsedGroupIds.toList() },
        restore = { ExternalSessionListState(it.toSet()) }
    )
) { ExternalSessionListState(emptySet()) }

/**
 * 侧栏「插件会话」区的展示状态与动作。抽成一个对象是为了让抽屉那几层
 * 只多一个参数，而不是每次新增一个回调就改一遍链路。
 */
@Stable
class ExternalSessionUiState internal constructor(
    val groups: List<ExternalSessionGroup>,
    val refreshError: String?,
    val selectedSessionId: String?,
    val listState: ExternalSessionListState,
    val onSelectSession: (ExternalSessionSummary) -> Unit,
    val onRetry: () -> Unit
) {
    /** 有分组或整轮刷新失败时才往会话列表里插插件区，否则不占地方。 */
    val hasContent: Boolean get() = groups.isNotEmpty() || refreshError != null
}

/**
 * [selectedSessionId] 与 [onSelectSession] 由宿主提供：宿主能真正把外部会话渲染进聊天区时
 * 传自己的当前会话与打开动作；未接入时留空，列表照常展示但点击不切换。
 */
@Composable
fun rememberExternalSessionUiState(
    viewModel: ExternalSessionViewModel,
    selectedSessionId: String? = null,
    onSelectSession: ((ExternalSessionSummary) -> Unit)? = null
): ExternalSessionUiState {
    val groups by viewModel.groups.collectAsState()
    val refreshError by viewModel.refreshError.collectAsState()
    val listState = rememberExternalSessionListState()
    // 侧栏每次进入组合时拉一次：插件装的会话源与它自己的会话列表都可能在这期间变过。
    LaunchedEffect(viewModel) { viewModel.refresh() }
    return remember(groups, refreshError, selectedSessionId, listState, onSelectSession) {
        ExternalSessionUiState(
            groups = groups,
            refreshError = refreshError,
            selectedSessionId = selectedSessionId,
            listState = listState,
            onSelectSession = { summary -> onSelectSession?.invoke(summary) },
            onRetry = viewModel::refresh
        )
    }
}

/**
 * 在抽屉会话列表顶部插入插件外部会话区：每个来源一个可折叠分组头 + 会话行。
 * 分组内加载失败或整轮刷新失败时给一行可点重试的提示；来源已注册但还没有会话时给空态。
 *
 * 直接扩展 [LazyListScope] 而不是自带滚动容器：抽屉的会话列表本身是 LazyColumn，
 * 嵌套一层会同时失去惰性与滚动联动。
 */
internal fun LazyListScope.externalSessionItems(
    state: ExternalSessionUiState,
    agentStates: Map<String, AgentUIState>
) {
    val refreshError = state.refreshError
    if (refreshError != null) {
        item(key = REFRESH_ERROR_ITEM_KEY, contentType = "external-error") {
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(R.string.plugins_session_refresh_failed),
                subtitle = refreshError,
                onClick = state.onRetry
            )
        }
    }
    state.groups.forEach { group ->
        val groupId = group.pluginId
        val expanded = state.listState.isExpanded(groupId)
        item(key = "external-group-$groupId", contentType = "external-group-header") {
            ExternalSessionGroupHeader(
                name = group.pluginName.ifBlank { groupId },
                sessionCount = group.sessions.size,
                expanded = expanded,
                loading = group.loading,
                onToggle = { state.listState.toggle(groupId) }
            )
        }
        if (!expanded) return@forEach
        val sourceError = group.error
        if (sourceError != null) {
            item(key = "external-error-$groupId", contentType = "external-error") {
                SettingsRow(
                    icon = FeatherIcons.RefreshCw,
                    title = stringResource(R.string.plugins_session_source_failed),
                    subtitle = sourceError,
                    onClick = state.onRetry
                )
            }
        } else if (group.sessions.isEmpty()) {
            item(key = "external-empty-$groupId", contentType = "external-empty") {
                SettingsEmptyState(
                    icon = FeatherIcons.MessageSquare,
                    title = stringResource(R.string.plugins_session_group_empty),
                    description = stringResource(R.string.plugins_session_group_empty_hint)
                )
            }
        }
        group.sessions.forEachIndexed { index, summary ->
            item(key = "external-session-${summary.id}", contentType = "external-session") {
                val agentState = agentStates[summary.id]
                ExternalSessionRow(
                    summary = summary,
                    selected = summary.id == state.selectedSessionId,
                    executing = summary.running ||
                        agentState is AgentUIState.Loading ||
                        agentState is AgentUIState.Streaming,
                    showDivider = index > 0 || sourceError != null,
                    onClick = { state.onSelectSession(summary) }
                )
            }
        }
    }
}

/** 一行外部会话：沿用抽屉会话行的样式与状态点，只在标题为空时补「未命名会话」。 */
@Composable
private fun ExternalSessionRow(
    summary: ExternalSessionSummary,
    selected: Boolean,
    executing: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit
) {
    val untitled = stringResource(R.string.storage_untitled_session)
    Column(modifier = Modifier.fillMaxWidth()) {
        if (showDivider) SettingsDivider()
        ChatSessionRow(
            session = summary.toChatSession(untitled),
            selected = selected,
            isExecuting = executing,
            pinned = summary.isPinned,
            onClick = onClick,
            onLongClick = {}
        )
    }
}

/**
 * 来源分组头：展开箭头 + 消息图标 + 插件名 + 会话数（加载时换成小转圈）。
 * 与工作区文件夹头同一套排版，只把文件夹图标换成消息图标以示区分。
 */
@Composable
private fun ExternalSessionGroupHeader(
    name: String,
    sessionCount: Int,
    expanded: Boolean,
    loading: Boolean,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (expanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.semanticColors.subtleText,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(Spacing.xs))
        Icon(
            imageVector = FeatherIcons.MessageSquare,
            contentDescription = null,
            tint = MaterialTheme.semanticColors.subtleText,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(Spacing.xs))
        Text(
            text = name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.semanticColors.subtleText
            )
        } else {
            Text(
                text = sessionCount.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.semanticColors.subtleText
            )
        }
    }
}

/** 外部会话摘要就够渲染一行：会话内容由插件持有，宿主只需要标题、时间与置顶态。 */
private fun ExternalSessionSummary.toChatSession(untitled: String): ChatSession = ChatSession(
    id = id,
    title = title.ifBlank { untitled },
    createdAt = updatedAt,
    updatedAt = updatedAt,
    workspacePath = workspaceId.orEmpty(),
    providerId = providerId,
    model = model,
    isPinned = isPinned
)
