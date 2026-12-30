package com.aharou.feature.settings.presentation.component

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.BatchDeleteConfirmDialog
import com.aharou.core.ui.ListSelectionState
import com.aharou.core.ui.SelectionAction
import com.aharou.core.ui.SelectionActionBar
import com.aharou.core.ui.SwipeToDeleteRow
import com.aharou.core.ui.rememberListSelectionState
import com.aharou.feature.agent.domain.prompt.InjectionBlock
import com.aharou.feature.agent.domain.prompt.PromptAuxFragment
import com.aharou.feature.agent.domain.prompt.PromptFragment
import com.aharou.feature.agent.domain.prompt.PromptFragmentSource
import com.aharou.feature.settings.presentation.InjectionBlockState
import com.aharou.feature.settings.presentation.PromptsUiState
import com.aharou.feature.settings.presentation.PromptsViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.CheckSquare
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.FileText
import compose.icons.feathericons.RotateCcw
import compose.icons.feathericons.Trash2
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * 编辑目标：区分「新建」与「编辑既有编号」。
 *
 * - [number] = null：新建一条编号片段
 * - 非 null：编辑该编号最终生效的片段
 */
internal data class PromptEditTarget(
    val number: Int? = null,
    val token: Long = System.nanoTime(),
    val projectRoot: String? = null,
    val rootCaptured: Boolean = false,
    val fragment: PromptFragment? = null
)

/**
 * 提示词页：顶部是「完全禁用内置提示词」开关与「重置自定义提示词」，下面是按编号列出的生效片段。
 *
 * 每行一张卡片（图标 + 编号·名称 + 摘要 + 来源徽章），长按行内容可拖拽调整顺序，
 * 点击进入详情预览（右上角再进编辑），来源可写时左滑删除。
 */
@Composable
internal fun PromptsSection(
    state: PromptsUiState,
    onOpenFragment: (PromptFragment) -> Unit,
    onReorder: (List<PromptFragment>) -> Unit,
    onToggleBuiltinDisabled: (Boolean) -> Unit,
    onToggleFragment: (Int, Boolean) -> Unit,
    // 重置是落盘操作，调用方只传 state 与单个片段的回调；按本目录其它分区的做法自持 ViewModel
    // （hiltViewModel 取同一 owner，与调用方拿到的实例相同，不会多一份磁盘读取）。
    promptsViewModel: PromptsViewModel = hiltViewModel()
) {
    // 只有项目层与全局层可删；没有自定义片段时重置入口置灰。
    val customCount = state.fragments.count { it.editable }
    var showResetConfirm by remember(state.projectRoot) { mutableStateOf(false) }
    var resetRoot by remember(state.projectRoot) { mutableStateOf(state.projectRoot) }
    var resetTargets by remember(state.projectRoot) { mutableStateOf(emptyList<PromptFragment>()) }
    val selection = androidx.compose.runtime.key(state.projectRoot) { rememberListSelectionState() }
    // 内置片段不可删，不在多选候选里：全选也只选可删的那些
    val selectionIds = state.fragments.filter { it.editable }.map { it.number.toString() }
    LaunchedEffect(selectionIds) { selection.retain(selectionIds) }
    var batchTargets by remember(state.projectRoot) { mutableStateOf<List<PromptFragment>?>(null) }
    // 正在编辑的按需片段（底栏里改正文）
    var editingAux by remember { mutableStateOf<PromptAuxFragment?>(null) }

    Column(modifier = Modifier.fillMaxSize()) {
        state.operationError?.let {
            Text(
                text = stringResource(if (it == "read") R.string.editor_load_failed else R.string.editor_save_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.xs)
            )
        }
        if (selection.selectionMode) {
            SelectionActionBar(
                selectedCount = selection.selectedCount,
                allSelected = selection.isAllSelected(selectionIds),
                onToggleSelectAll = { selection.toggleSelectAll(selectionIds) },
                onExit = { selection.exit() },
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(top = Spacing.sm),
                actions = listOf(
                    SelectionAction(
                        icon = FeatherIcons.Trash2,
                        label = stringResource(R.string.common_delete),
                        onClick = {
                            batchTargets = state.fragments.filter { it.editable && it.number.toString() in selection.selectedIds }
                        },
                        destructive = true
                    )
                )
            )
        } else {
            SettingsGroup(
                modifier = Modifier
                    .padding(horizontal = Spacing.lg)
                    .padding(top = Spacing.sm)
                    // 横屏大字时限制固定区，避免片段列表被挤到零高度。
                    .layout { measurable, constraints ->
                        val limit = if (constraints.hasBoundedHeight) {
                            maxOf(constraints.minHeight, constraints.maxHeight / 2)
                        } else constraints.maxHeight
                        val card = measurable.measure(constraints.copy(maxHeight = limit))
                        layout(card.width, card.height) { card.placeRelative(0, 0) }
                    }
                    .verticalScroll(rememberScrollState())
            ) {
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.prompts_disable_builtin),
                    subtitle = stringResource(R.string.prompts_disable_builtin_hint),
                    trailing = {
                        AppSwitch(checked = state.builtinDisabled, onCheckedChange = onToggleBuiltinDisabled)
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.RotateCcw,
                    title = stringResource(R.string.prompts_reset_custom),
                    subtitle = stringResource(R.string.prompts_reset_custom_hint),
                    enabled = customCount > 0,
                    onClick = {
                        resetRoot = state.projectRoot
                        resetTargets = state.resetTargets
                        showResetConfirm = true
                    }
                )
            }
            // 长按已被拖拽排序占用，多选入口只能放在列表上方
            if (customCount > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { selection.enterSelectionMode() }) {
                        Icon(
                            imageVector = FeatherIcons.CheckSquare,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.provider_models_select))
                    }
                }
            }
        }

        if (state.fragments.isEmpty()) {
            Text(
                text = stringResource(R.string.prompts_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp)
            )
        } else {
            PromptList(
                fragments = state.fragments,
                orderRevision = state.orderRevision,
                auxFragments = state.auxFragments,
                blocks = state.blocks,
                selection = selection,
                builtinDisabled = state.builtinDisabled,
                onOpenFragment = onOpenFragment,
                onDeleteFragment = { promptsViewModel.deleteFragments(state.projectRoot, listOf(it)) },
                onReorder = onReorder,
                onToggleFragment = onToggleFragment,
                onToggleBlock = { block, enabled -> promptsViewModel.setBlockEnabled(block, enabled) },
                onToggleAux = { aux, enabled -> promptsViewModel.setAuxEnabled(aux.name, enabled) },
                onOpenAux = { aux -> editingAux = aux }
            )
        }
    }

    batchTargets?.let { targets ->
        BatchDeleteConfirmDialog(
            title = stringResource(R.string.common_delete),
            message = stringResource(R.string.common_batch_delete_confirm, targets.size),
            onConfirm = {
                batchTargets = null
                promptsViewModel.deleteFragments(state.projectRoot, targets) { saved -> if (saved) selection.exit() }
            },
            onDismiss = { batchTargets = null }
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.prompts_reset_custom)) },
            text = { Text(stringResource(R.string.prompts_reset_custom_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetConfirm = false
                    promptsViewModel.deleteFragments(resetRoot, resetTargets, reset = true)
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    editingAux?.let { aux ->
        val root = remember(aux) { state.projectRoot }
        var busy by remember(aux) { mutableStateOf(false) }
        var failed by remember(aux) { mutableStateOf(false) }
        TextContentEditorSheet(
            key = aux.name,
            title = aux.name,
            hint = stringResource(R.string.prompts_aux_editor_hint),
            initialContent = aux.content,
            busy = busy,
            failed = failed,
            onDismiss = { if (!busy) editingAux = null },
            onSave = { content ->
                if (!busy) {
                    busy = true
                    failed = false
                    promptsViewModel.saveAuxFragment(aux.name, content, aux, root) { saved ->
                        busy = false
                        failed = !saved
                        if (saved) editingAux = null
                    }
                }
            }
        )
    }
}

/**
 * 片段列表。拖拽时只更新本地顺序（不落盘），松手才把最终顺序交给 [onReorder] 持久化，
 * 避免拖动过程中反复写盘 + 重读导致列表抽搐。
 */
@Composable
private fun PromptList(
    fragments: List<PromptFragment>,
    orderRevision: Long,
    auxFragments: List<PromptAuxFragment>,
    blocks: List<InjectionBlockState>,
    selection: ListSelectionState,
    builtinDisabled: Boolean,
    onOpenFragment: (PromptFragment) -> Unit,
    onDeleteFragment: (PromptFragment) -> Unit,
    onReorder: (List<PromptFragment>) -> Unit,
    onToggleFragment: (Int, Boolean) -> Unit,
    onToggleBlock: (InjectionBlock, Boolean) -> Unit,
    onToggleAux: (PromptAuxFragment, Boolean) -> Unit,
    onOpenAux: (PromptAuxFragment) -> Unit
) {
    var localFragments by remember(orderRevision, fragments) { mutableStateOf(fragments) }

    val listState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
        // 列表下标包含区块标题和开关，不能直接用来移动片段。
        val source = localFragments.indexOfFirst { it.stableReorderKey == from.key }
        val target = localFragments.indexOfFirst { it.stableReorderKey == to.key }
        if (source >= 0 && target >= 0 && source != target) {
            localFragments = localFragments.toMutableList().apply { add(target, removeAt(source)) }
        }
    }
    val hapticFeedback = LocalHapticFeedback.current

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        contentPadding = PaddingValues(top = Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (blocks.isNotEmpty()) {
            item(key = "blocks-header") {
                SettingsGroupHeader(text = stringResource(R.string.prompts_blocks_title))
            }
            items(items = blocks, key = { state -> "block:${state.block.key}" }) { blockState ->
                BlockSwitchRow(
                    state = blockState,
                    onToggle = { onToggleBlock(blockState.block, it) }
                )
            }
            item(key = "fragments-header") {
                SettingsGroupHeader(text = stringResource(R.string.prompts_fragments_title))
            }
        }
        items(items = localFragments, key = { it.stableReorderKey }) { fragment ->
            ReorderableItem(state = reorderableState, key = fragment.stableReorderKey) { isDragging ->
                val dragScale by animateFloatAsState(
                    targetValue = if (isDragging) 0.97f else 1f,
                    animationSpec = tween(durationMillis = if (isDragging) 120 else 220),
                    label = "promptDragScale"
                )
                val dragElevation by animateDpAsState(
                    targetValue = if (isDragging) 8.dp else 0.dp,
                    animationSpec = tween(durationMillis = if (isDragging) 120 else 220),
                    label = "promptDragElevation"
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.semanticColors.cardSurface,
                    shadowElevation = dragElevation,
                    modifier = Modifier
                        .fillMaxWidth()
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer {
                            scaleX = dragScale
                            scaleY = dragScale
                        }
                ) {
                    PromptRow(
                        fragment = fragment,
                        onClick = { onOpenFragment(fragment) },
                        onDelete = { onDeleteFragment(fragment) },
                        deleteEnabled = fragment.editable,
                        // 「完全禁用内置提示词」开着时，内置/本地的单片段开关不再生效，置灰避免无反应
                        toggleEnabled = !builtinDisabled || fragment.custom,
                        onToggle = { onToggleFragment(fragment.number, it) },
                        selectionMode = selection.selectionMode,
                        selected = selection.isSelected(fragment.number.toString()),
                        onToggleSelect = { selection.toggle(fragment.number.toString()) },
                        // 多选态下拖拽排序停用：长按已经变成选中，再抢手势会两边都不灵
                        dragModifier = if (selection.selectionMode) Modifier else Modifier.longPressDraggableHandle(
                            onDragStarted = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            },
                            onDragStopped = {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                if (localFragments != fragments) onReorder(localFragments)
                            }
                        )
                    )
                }
            }
        }

        // 按需片段（plan-mode / auto-mode / 子代理基线 / 工作区规约等）不进静态基线，单独一段列出
        if (auxFragments.isNotEmpty()) {
            item(key = "aux-header") {
                SettingsGroupHeader(text = stringResource(R.string.prompts_aux_title))
            }
            items(items = auxFragments, key = { aux -> "aux:${aux.name}" }) { aux ->
                AuxFragmentRow(
                    fragment = aux,
                    onOpen = { onOpenAux(aux) },
                    onToggle = { onToggleAux(aux, it) }
                )
            }
        }
    }
}

/** 动态注入区块的开关行：技能清单、记忆索引、工作区等整段可一键停掉。 */
@Composable
private fun BlockSwitchRow(
    state: InjectionBlockState,
    onToggle: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.semanticColors.cardSurface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg, end = Spacing.sm, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = blockLabel(state.block),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(end = Spacing.sm)
            )
            AppSwitch(checked = state.enabled, onCheckedChange = onToggle)
        }
    }
}

/** 区块的名字；[InjectionBlock] 新增条目时这里要同步补一条。 */
@Composable
private fun blockLabel(block: InjectionBlock): String = stringResource(
    when (block) {
        InjectionBlock.SOUL -> R.string.prompts_block_soul
        InjectionBlock.ARCHIVE -> R.string.prompts_block_archive
        InjectionBlock.SKILLS -> R.string.prompts_block_skills
        InjectionBlock.SUB_AGENTS -> R.string.prompts_block_sub_agents
        InjectionBlock.TEAMS -> R.string.prompts_block_teams
        InjectionBlock.MEMORIES -> R.string.prompts_block_memories
        InjectionBlock.PROJECT_RULES -> R.string.prompts_block_project_rules
        InjectionBlock.WORKSPACE -> R.string.prompts_block_workspace
        InjectionBlock.RULES -> R.string.prompts_block_rules
        InjectionBlock.WORKSPACE_TYPE -> R.string.prompts_block_workspace_type
        InjectionBlock.MODEL_IDENTITY -> R.string.prompts_block_model_identity
        InjectionBlock.INBOX -> R.string.prompts_block_inbox
        InjectionBlock.TIME -> R.string.prompts_block_time
        InjectionBlock.WORKSPACE_CHANGE -> R.string.prompts_block_workspace_change
    }
)

/** 按需片段行：名称 + 来源徽章 + 开关；点行进底栏改正文。 */
@Composable
private fun AuxFragmentRow(
    fragment: PromptAuxFragment,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.semanticColors.cardSurface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(start = Spacing.lg, end = Spacing.xs, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FragmentHeading(
                title = fragment.title,
                source = fragment.source,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(Spacing.sm))
            AppSwitch(checked = fragment.enabled, onCheckedChange = onToggle)
        }
    }
}

/** 单条片段行：图标 + 编号·名称 + 摘要 + 来源徽章 + 开关；长按内容区拖拽排序，左滑删除。 */
@Composable
private fun PromptRow(
    fragment: PromptFragment,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    deleteEnabled: Boolean,
    dragModifier: Modifier,
    toggleEnabled: Boolean = true,
    onToggle: (Boolean) -> Unit = {},
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelect: () -> Unit = {}
) {
    val sortDescription = stringResource(R.string.prompts_sort_long_press)
    val toggleDescription = stringResource(R.string.prompts_fragment_toggle)
    val row: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Spacing.lg, end = Spacing.xs, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .then(dragModifier)
                    // 拖拽仅在非多选态可用，选中时不再保留「长按拖动排序」的无障碍描述
                    .then(if (selectionMode) Modifier else Modifier.semantics { contentDescription = sortDescription }),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = FeatherIcons.FileText,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(Spacing.md))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                    FragmentHeading(
                        title = "%02d · %s".format(fragment.number, fragment.title),
                        source = fragment.source,
                        numbered = true
                    )
                    if (fragment.description.isNotBlank()) {
                        Text(
                            text = fragment.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(Spacing.sm))
            if (selectionMode) {
                Icon(
                    imageVector = FeatherIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.size(18.dp)
                )
            } else {
                AppSwitch(
                    checked = fragment.enabled,
                    onCheckedChange = onToggle,
                    enabled = toggleEnabled,
                    modifier = Modifier
                        .padding(end = Spacing.xs)
                        .semantics { contentDescription = toggleDescription }
                )
            }
        }
    }

    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onClick,
        deleteEnabled = deleteEnabled,
        selectionMode = selectionMode,
        selected = selected,
        onToggleSelect = onToggleSelect,
        selectable = deleteEnabled
    ) { row() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FragmentHeading(
    title: String,
    source: PromptFragmentSource,
    modifier: Modifier = Modifier,
    numbered: Boolean = false
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = if (numbered) MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium)
                else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        SourceBadge(source)
    }
}

/** 来源徽章：一眼看出该编号的内容来自哪一层。 */
@Composable
private fun SourceBadge(source: PromptFragmentSource) {
    val color = when (source) {
        PromptFragmentSource.PROJECT -> MaterialTheme.colorScheme.primary
        PromptFragmentSource.GLOBAL -> MaterialTheme.colorScheme.tertiary
        PromptFragmentSource.LOCAL -> MaterialTheme.colorScheme.secondary
        PromptFragmentSource.BUILTIN -> MaterialTheme.semanticColors.subtleText
    }
    Text(
        text = stringResource(
            when (source) {
                PromptFragmentSource.PROJECT -> R.string.prompts_source_project
                PromptFragmentSource.GLOBAL -> R.string.prompts_source_global
                PromptFragmentSource.LOCAL -> R.string.prompts_source_local
                PromptFragmentSource.BUILTIN -> R.string.prompts_source_builtin
            }
        ),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.xs))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}
