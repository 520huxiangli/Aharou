package com.aharou.feature.settings.presentation.component

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.SegmentedTabs
import com.aharou.feature.agent.domain.rule.RuleFileRepository
import com.aharou.feature.agent.domain.rule.RuleRepository
import com.aharou.feature.settings.presentation.FragmentError
import com.aharou.feature.settings.presentation.RuleEditTarget
import com.aharou.feature.settings.presentation.RuleScope
import com.aharou.feature.settings.presentation.RulesUiState
import com.aharou.feature.settings.presentation.RulesViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2

private val FragmentError.messageRes: Int get() = when (this) {
    FragmentError.INVALID_NAME -> R.string.rules_fragment_error_name
    FragmentError.DUPLICATE -> R.string.rules_fragment_error_duplicate
    FragmentError.IO -> R.string.rules_fragment_error_io
    FragmentError.CONFLICT -> R.string.editor_save_conflict_title
}

@Composable
private fun readFailure(bytes: Long?): String = if (bytes == null) stringResource(R.string.editor_load_failed)
    else stringResource(R.string.editor_file_too_large, bytes / (1024 * 1024))

/**
 * 规则页：列表列出全局 / 项目两份主规则与各自的 `rules.d` 片段，点任一条进详情页编辑。
 *
 * 版式照记忆分区来——进详情后顶部是「返回 / 删除」两行，下面是输入框与自动保存提示，
 * 而不是把大输入框直接摊在列表上。
 */
@Composable
internal fun RulesSection(
    state: RulesUiState,
    viewModel: RulesViewModel = hiltViewModel()
) {
    var scopeTab by rememberSaveable { mutableStateOf(0) }
    val editing = state.editing
    BackHandler(enabled = editing != null, onBack = viewModel::closeEdit)
    if (editing != null) {
        val app = LocalContext.current.applicationContext
        DisposableEffect(viewModel) {
            viewModel.onEditorAttached()
            onDispose {
                viewModel.onEditorDetached { error ->
                    Toast.makeText(app, error.messageRes, Toast.LENGTH_LONG).show()
                }
            }
        }
        RuleEditorPane(
            target = editing,
            document = if (editing.scope == RuleScope.GLOBAL) state.global else state.project,
            name = state.editingName,
            content = state.editingContent,
            closing = state.closing,
            error = state.fragmentError,
            onBack = viewModel::closeEdit,
            onDiscard = viewModel::discardDraft,
            onName = { viewModel.updateDraft(name = it) },
            onContent = { viewModel.updateDraft(content = it) },
            onDelete = viewModel::deleteEditing
        )
        return
    }

    var busy by remember { mutableStateOf(false) }
    var builtinError by remember { mutableStateOf<FragmentError?>(null) }
    // 正在编辑正文的按需规则块（底栏里改）
    var editingBuiltin by remember { mutableStateOf<RuleRepository.RuleEntry?>(null) }
    // 新建按需规则：先问名字再建空文件，建完在列表里点进去写正文。
    var creatingBuiltin by remember { mutableStateOf(false) }
    var newBuiltinName by remember { mutableStateOf("") }
    val scope = if (scopeTab == 0) RuleScope.GLOBAL else RuleScope.PROJECT
    val document = if (scopeTab == 0) state.global else state.project
    val enabled = if (scopeTab == 0) !state.loading else !state.loading && state.hasWorkspace

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = Spacing.xl)
    ) {
        // 与记忆页一致：顶部先选作用域，下面只铺一份列表，而不是两组卡片上下堆着
        SegmentedTabs(
            selected = scopeTab,
            labels = listOf(
                stringResource(R.string.rules_global_title),
                stringResource(R.string.rules_project_title)
            ),
            onSelect = { scopeTab = it },
            modifier = Modifier
                .padding(horizontal = Spacing.lg)
                .padding(top = Spacing.sm)
        )
        Spacer(Modifier.height(Spacing.md))
        if (!state.loading && scopeTab == 1 && !state.hasWorkspace) {
            Text(
                text = stringResource(R.string.rules_no_workspace),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.semanticColors.warning,
                modifier = Modifier.padding(horizontal = Spacing.lg).padding(top = Spacing.sm)
            )
        } else if (document == null && !state.loading) {
            Text(readFailure(null), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(Spacing.lg))
        } else {
            RuleListGroup(
                document = document,
                enabled = enabled,
                onOpenRule = { viewModel.openRule(scope) },
                onOpenFragment = { name -> viewModel.openFragment(scope, name) },
                onNewFragment = { viewModel.startNewFragment(scope) }
            )
            if (state.openFailed) {
                Text(readFailure(state.largeFragment), color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(Spacing.lg))
            }
        }
        if (state.builtinFailed) {
            Text(stringResource(R.string.rules_save_failed), color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(Spacing.lg))
        }
        BuiltinRuleGroup(
            rules = state.builtin,
            onToggle = viewModel::setBuiltinEnabled,
            onOpen = { entry -> builtinError = null; editingBuiltin = entry },
            onNew = {
                builtinError = null
                newBuiltinName = ""
                creatingBuiltin = true
            }
        )
    }

    if (creatingBuiltin) {
        AlertDialog(
            onDismissRequest = { if (!busy) creatingBuiltin = false },
            title = { Text(stringResource(R.string.rules_builtin_new)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(
                        text = stringResource(R.string.rules_builtin_new_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AppTextField(
                        value = newBuiltinName,
                        onValueChange = {
                            newBuiltinName = it
                            builtinError = viewModel.builtinNameError(it)
                        },
                        enabled = !busy,
                        isError = builtinError != null,
                        singleLine = true,
                        label = stringResource(R.string.rules_builtin_name)
                    )
                    builtinError?.let {
                        val message = when (it) {
                            FragmentError.INVALID_NAME -> R.string.mcp_name_invalid
                            FragmentError.DUPLICATE -> R.string.file_browser_paste_conflict_title
                            else -> R.string.rules_save_failed
                        }
                        Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && newBuiltinName.isNotBlank() && builtinError == null,
                    onClick = {
                        busy = true
                        viewModel.createBuiltinRule(newBuiltinName) { error ->
                            busy = false
                            builtinError = error
                            if (error == null) creatingBuiltin = false
                        }
                    }
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { creatingBuiltin = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    editingBuiltin?.let { entry ->
        val done: (Boolean) -> Unit = { success ->
            busy = false
            if (success) editingBuiltin = null else builtinError = FragmentError.IO
        }
        TextContentEditorSheet(
            key = entry.name,
            title = entry.name,
            hint = stringResource(if (builtinError == null) R.string.rules_builtin_editor_hint else R.string.rules_save_failed),
            initialContent = entry.content,
            busy = busy,
            onDismiss = { if (!busy) editingBuiltin = null },
            onSave = { content ->
                if (!busy) {
                    busy = true
                    viewModel.saveBuiltinOverride(entry.name, content, done)
                }
            },
            onDelete = if (entry.overridden || entry.userDefined) {
                {
                    if (!busy) {
                        busy = true
                        viewModel.deleteBuiltinRule(entry.name, done)
                    }
                }
            } else null,
            deleteLabel = if (entry.overridden) {
                stringResource(R.string.rules_builtin_reset)
            } else {
                stringResource(R.string.rules_builtin_delete)
            }
        )
    }
}

/** 按需规则块（内置 `assets/rules` + `~/.aharou/rules` 覆盖）：单条开关 + 点行改正文。 */
@Composable
private fun BuiltinRuleGroup(
    rules: List<RuleRepository.RuleEntry>,
    onToggle: (String, Boolean) -> Unit,
    onOpen: (RuleRepository.RuleEntry) -> Unit,
    onNew: () -> Unit
) {
    Spacer(Modifier.height(Spacing.lg))
    SettingsGroupHeader(text = stringResource(R.string.rules_builtin_title))
    SettingsGroup(modifier = Modifier.padding(horizontal = Spacing.lg)) {
        rules.forEachIndexed { index, entry ->
            if (index > 0) SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.FileText,
                title = entry.name,
                subtitle = if (entry.unreadable) readFailure(entry.tooLargeBytes)
                    else entry.description.ifBlank { stringResource(R.string.rules_builtin_subtitle) },
                onClick = if (entry.unreadable) null else ({ onOpen(entry) }),
                trailing = {
                    AppSwitch(checked = entry.enabled, onCheckedChange = { onToggle(entry.name, it) })
                }
            )
        }
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.Plus,
            title = stringResource(R.string.rules_builtin_new),
            subtitle = stringResource(R.string.rules_builtin_new_hint),
            onClick = onNew
        )
    }
}

/** 一个作用域的列表：主规则一行 + `rules.d` 片段若干行 + 新建片段。 */
@Composable
private fun RuleListGroup(
    document: RuleFileRepository.RuleDocument?,
    enabled: Boolean,
    onOpenRule: () -> Unit,
    onOpenFragment: (String) -> Unit,
    onNewFragment: () -> Unit
) {
    SettingsGroup(modifier = Modifier.padding(horizontal = Spacing.lg)) {
        SettingsRow(
            icon = FeatherIcons.FileText,
            title = document?.fileName ?: stringResource(R.string.rules_open_rule),
            subtitle = ruleSummary(document),
            enabled = enabled && document?.tooLargeBytes == null,
            onClick = onOpenRule
        )
        val fragments = document?.fragments.orEmpty()
        for (name in fragments) {
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.FileText,
                title = name,
                subtitle = stringResource(R.string.rules_fragment_subtitle),
                enabled = enabled,
                onClick = { onOpenFragment(name) }
            )
        }
        SettingsDivider()
        SettingsRow(
            icon = FeatherIcons.Plus,
            title = stringResource(R.string.rules_fragment_new),
            enabled = enabled,
            onClick = onNewFragment
        )
    }
}

/** 主规则一行的副标题：没配显示「未配置」，配了给字数与生效路径。 */
@Composable
private fun ruleSummary(document: RuleFileRepository.RuleDocument?): String {
    if (document == null) return stringResource(R.string.rules_loading)
    if (document.tooLargeBytes != null) return readFailure(document.tooLargeBytes)
    val chars = document.content.trim().length
    if (chars == 0 && document.fragments.isEmpty()) return stringResource(R.string.rules_summary_none)
    return stringResource(R.string.rules_file_path, document.displayPath)
}

/** 规则详情页：顶部返回 / 删除，下面输入框与自动保存提示。 */
@Composable
private fun RuleEditorPane(
    target: RuleEditTarget,
    document: RuleFileRepository.RuleDocument?,
    name: String,
    content: String,
    closing: Boolean,
    error: FragmentError?,
    onBack: () -> Unit,
    onDiscard: () -> Unit,
    onName: (String) -> Unit,
    onContent: (String) -> Unit,
    onDelete: () -> Unit
) {
    val isFragment = target.isNew || target.fragment != null
    var confirmDelete by remember { mutableStateOf(false) }

    val title = when {
        target.isNew -> stringResource(R.string.rules_fragment_new)
        isFragment -> target.fragment.orEmpty()
        target.scope == RuleScope.GLOBAL -> stringResource(R.string.rules_global_title)
        else -> stringResource(R.string.rules_project_title)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(bottom = Spacing.xl)
    ) {
        SettingsGroup(modifier = Modifier.padding(horizontal = Spacing.lg)) {
            SettingsRow(
                icon = FeatherIcons.ArrowLeft,
                title = stringResource(R.string.rules_back),
                onClick = onBack
            )
            if (!target.isNew && (isFragment || document?.exists == true || content.isNotEmpty())) {
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Trash2,
                    title = stringResource(R.string.common_delete),
                    enabled = !closing,
                    onClick = { confirmDelete = true }
                )
            }
        }

        SettingsGroupHeader(text = title)
        SettingsGroup(modifier = Modifier.padding(horizontal = Spacing.lg)) {
            Column(modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp)) {
                if (document != null && !isFragment) {
                    Text(
                        text = stringResource(R.string.rules_file_path, document.displayPath),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                        color = MaterialTheme.semanticColors.subtleText
                    )
                    Spacer(Modifier.height(Spacing.sm))
                }
                if (isFragment) {
                    AppTextField(
                        value = name,
                        onValueChange = onName,
                        label = stringResource(R.string.rules_fragment_name),
                        enabled = !closing,
                        supportingText = { Text(stringResource(R.string.rules_fragment_name_hint)) }
                    )
                    Spacer(Modifier.height(Spacing.sm))
                }
                AppTextField(
                    value = content,
                    onValueChange = onContent,
                    label = stringResource(R.string.rules_fragment_content),
                    singleLine = false,
                    maxLines = 30,
                    enabled = !closing
                )
                if (error != null) {
                    Spacer(Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(error.messageRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    TextButton(onClick = onDiscard) { Text(stringResource(R.string.editor_close_tab_discard)) }
                } else {
                    Spacer(Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(R.string.rules_auto_save_hint),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { if (!closing) confirmDelete = false },
            title = { Text(stringResource(R.string.rules_delete_title)) },
            text = {
                Text(
                    if (isFragment) {
                        stringResource(R.string.rules_fragment_delete_confirm, target.fragment.orEmpty())
                    } else {
                        stringResource(R.string.rules_delete_rule_confirm)
                    }
                )
            },
            confirmButton = {
                TextButton(enabled = !closing, onClick = {
                    confirmDelete = false
                    onDelete()
                }) {
                    Text(stringResource(R.string.common_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
