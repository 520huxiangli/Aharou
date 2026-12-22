package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppTextField
import com.aharou.feature.extension.domain.ExtensionEntry
import com.aharou.feature.extension.domain.ExtensionKind
import com.aharou.feature.extension.domain.ExtensionState
import com.aharou.feature.settings.presentation.ExtensionsViewModel
import com.aharou.feature.settings.presentation.component.extension.ExtensionEntryRow
import com.aharou.feature.settings.presentation.component.extension.ExtensionExportFeedback
import com.aharou.feature.settings.presentation.component.extension.extensionKindLabelRes
import compose.icons.FeatherIcons
import compose.icons.feathericons.Book
import compose.icons.feathericons.Box
import compose.icons.feathericons.Database
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Package
import compose.icons.feathericons.Search

/**
 * 扩展统一入口：把插件 / 技能 / MCP / 知识库 / 连接器五类收进一张列表，按类型筛选、按关键词搜索。
 *
 * 本页只负责「看 + 转发」：插件的启停与卸载就地完成，其余类型的安装 / 编辑仍在各自原页，
 * 由每行右下的「管理」按钮跳到那里（[onOpenSection]）。
 */
@Composable
internal fun ExtensionsSection(
    onOpenSection: (SettingsSection) -> Unit,
    viewModel: ExtensionsViewModel = hiltViewModel(),
) {
    val entries by viewModel.visibleEntries.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val kindFilter by viewModel.kindFilter.collectAsStateWithLifecycle()
    val exporting by viewModel.exporting.collectAsStateWithLifecycle()
    val exportableIds by viewModel.exportableIds.collectAsStateWithLifecycle()
    val busyEntryId by viewModel.busyEntryId.collectAsStateWithLifecycle()
    var pendingUninstall by remember { mutableStateOf<ExtensionEntry?>(null) }

    // 导出的分享/失败反馈挂在这里：两者都是全局一次性动作，不能随行重组反复触发
    ExtensionExportFeedback(viewModel)

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Spacing.lg,
                end = Spacing.lg,
                top = Spacing.sm,
                bottom = Spacing.xl
            ),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            item(key = "kind-chips", contentType = "chips") {
                ExtensionKindChips(selected = kindFilter, onSelect = viewModel::setKindFilter)
            }

            item(key = "search", contentType = "search") {
                AppTextField(
                    value = query,
                    onValueChange = viewModel::search,
                    placeholder = stringResource(R.string.extension_search_hint),
                    leadingIcon = {
                        Icon(
                            FeatherIcons.Search,
                            contentDescription = null,
                            tint = MaterialTheme.semanticColors.subtleText
                        )
                    }
                )
            }

            error?.let { err ->
                item(key = "error", contentType = "error") {
                    Text(
                        text = stringResource(R.string.extension_load_failed, err),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            // 去原页的入口常驻最上面：某一类可能一条都没有（如还没配过 MCP），但路不能断
            // ——曾经把它挂在列表末尾、且要求列表非空才渲染，结果空分类下整块功能都进不去。
            kindFilter?.let { kind ->
                item(key = "jump-${kind.name}", contentType = "jump") {
                    SettingsGroup {
                        SettingsRow(
                            icon = extensionJumpIcon(kind),
                            title = stringResource(extensionJumpSection(kind).titleRes),
                            subtitle = stringResource(R.string.extension_open_original_hint),
                            onClick = { onOpenSection(extensionJumpSection(kind)) }
                        )
                    }
                }
            }

            when {
                loading && entries.isEmpty() -> item(key = "loading", contentType = "hint") {
                    HintText(stringResource(R.string.extension_loading))
                }
                entries.isEmpty() -> item(key = "empty", contentType = "hint") {
                    HintText(stringResource(R.string.extension_empty))
                }
                else -> itemsIndexed(
                    items = entries,
                    key = { _, entry -> entry.id },
                    contentType = { _, _ -> "extension-row" }
                ) { index, entry ->
                    LazyGroupItem(index = index, count = entries.size) {
                        ExtensionEntryRow(
                            entry = entry,
                            busy = busyEntryId == entry.id,
                            anyBusy = busyEntryId != null,
                            onAction = {
                                // 运行中则停用，其余状态则启用；非插件条目由原页处理，视图层直接忽略。
                                viewModel.setPluginEnabled(entry.id, entry.state != ExtensionState.RUNNING)
                            },
                            onUninstall = { pendingUninstall = entry },
                            onOpenOriginal = { onOpenSection(extensionJumpSection(entry.kind)) },
                            onExport = if (entry.id in exportableIds) {
                                { viewModel.exportEntry(entry.id) }
                            } else null,
                            exportBusy = exporting,
                        )
                    }
                }
            }
        }
    }

    pendingUninstall?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text(stringResource(R.string.extension_uninstall_title)) },
            text = { Text(stringResource(R.string.extension_uninstall_message, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.uninstallPlugin(target.id)
                    pendingUninstall = null
                }) {
                    Text(stringResource(R.string.extension_uninstall_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = null }) {
                    Text(stringResource(R.string.extension_cancel))
                }
            }
        )
    }
}

/** 类型筛选 chips：全部 + 五类，横向可滑，源多了也不会挤成两行。 */
@Composable
private fun ExtensionKindChips(selected: ExtensionKind?, onSelect: (ExtensionKind?) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilterChip(
            selected = selected == null,
            onClick = { onSelect(null) },
            label = { Text(stringResource(R.string.extension_kind_all)) }
        )
        ExtensionKind.entries.forEach { kind ->
            FilterChip(
                selected = selected == kind,
                onClick = { onSelect(kind) },
                label = { Text(stringResource(extensionKindLabelRes(kind))) }
            )
        }
    }
}

/** 走哪个 [SettingsSection] 去管这一类扩展。 */
internal fun extensionJumpSection(kind: ExtensionKind): SettingsSection = when (kind) {
    ExtensionKind.PLUGIN -> SettingsSection.Plugins
    ExtensionKind.SKILL -> SettingsSection.Skills
    ExtensionKind.MCP -> SettingsSection.Mcp
    ExtensionKind.KNOWLEDGE -> SettingsSection.Knowledge
    ExtensionKind.CONNECTOR -> SettingsSection.Connectors
}

private fun extensionJumpIcon(kind: ExtensionKind): ImageVector = when (kind) {
    ExtensionKind.PLUGIN -> FeatherIcons.Package
    ExtensionKind.SKILL -> FeatherIcons.Book
    ExtensionKind.MCP -> FeatherIcons.Box
    ExtensionKind.KNOWLEDGE -> FeatherIcons.Database
    ExtensionKind.CONNECTOR -> FeatherIcons.Globe
}

@Composable
private fun HintText(text: String) {
    Text(
        text = text,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
}
