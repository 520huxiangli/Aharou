package com.aharou.feature.git.presentation.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.git.domain.model.GitFileChange
import com.aharou.feature.git.domain.model.GitPendingOperation
import com.aharou.feature.git.domain.model.GitStash
import com.aharou.feature.git.domain.model.GitStatus
import compose.icons.FeatherIcons
import compose.icons.feathericons.Archive
import compose.icons.feathericons.Check
import compose.icons.feathericons.DownloadCloud
import compose.icons.feathericons.Minus
import compose.icons.feathericons.Plus
import compose.icons.feathericons.UploadCloud

@Composable
internal fun StatusTab(
    status: GitStatus?,
    busy: Boolean,
    hasRemote: Boolean,
    hasIdentity: Boolean,
    stashes: List<GitStash> = emptyList(),
    stashesLoading: Boolean = false,
    untrackedDirFiles: Map<String, List<String>>,
    untrackedDirLoading: String?,
    listState: LazyListState,
    onStage: (String) -> Unit,
    onUnstage: (String) -> Unit,
    onStageAll: () -> Unit,
    onUnstageAll: () -> Unit,
    onCommit: () -> Unit,
    onPull: () -> Unit,
    onPush: () -> Unit,
    onFileDiff: (String) -> Unit,
    onStagedFileDiff: (String) -> Unit,
    onUntrackedDiff: (String) -> Unit,
    onRevert: (String, Boolean) -> Unit,
    onRevertAll: () -> Unit,
    onDeleteUntracked: (String) -> Unit,
    onToggleUntrackedDir: (String) -> Unit,
    onCopyPath: (String) -> Unit,
    onStashSave: (String?, Boolean) -> Unit = { _, _ -> },
    onStashPop: (String) -> Unit = {},
    onStashApply: (String) -> Unit = {},
    onStashDrop: (String) -> Unit = {},
    onStashClear: () -> Unit = {},
    onAbortMerge: () -> Unit = {},
    onUseOurs: (String) -> Unit = {},
    onUseTheirs: (String) -> Unit = {},
    onAddToGitignore: (String) -> Unit = {},
    onNavigateToCredentials: () -> Unit = {}
) {
    val s = status
    val clean = s == null || (
        s.staged.isEmpty() &&
            s.unstaged.isEmpty() &&
            s.untracked.isEmpty() &&
            s.conflicted.isEmpty() &&
            !s.isMerging &&
            s.pendingOperation == GitPendingOperation.NONE
        )
    val hasChanges = !clean
    var showUnstageAllConfirm by remember { mutableStateOf(false) }
    var showRevertAllConfirm by remember { mutableStateOf(false) }
    var showStashSheet by remember { mutableStateOf(false) }
    var showAbortMergeConfirm by remember { mutableStateOf(false) }
    var pendingDropStash by remember { mutableStateOf<String?>(null) }
    var showClearStashConfirm by remember { mutableStateOf(false) }
    // 长按文件行弹出的操作菜单；null 表示未打开。
    var actionSheet by remember { mutableStateOf<FileMenu?>(null) }
    // 回退与删除都会丢数据，先经确认弹窗再执行。
    var pendingRevert by remember { mutableStateOf<RevertTarget?>(null) }
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    // 采用某一侧会用该版本覆盖工作区文件，先经确认弹窗再执行。
    var pendingConflict by remember { mutableStateOf<ConflictTarget?>(null) }

    fun conflictedMenu(file: GitFileChange) = FileMenu(
        path = file.path,
        actions = listOf(
            FileAction.ViewDiff { onFileDiff(file.path) },
            FileAction.UseOurs { pendingConflict = ConflictTarget(file.path, useOurs = true) },
            FileAction.UseTheirs { pendingConflict = ConflictTarget(file.path, useOurs = false) },
            FileAction.Stage { onStage(file.path) },
            FileAction.CopyPath { onCopyPath(file.path) }
        )
    )

    fun stagedMenu(file: GitFileChange) = FileMenu(
        path = file.path,
        actions = listOf(
            FileAction.ViewDiff { onStagedFileDiff(file.path) },
            FileAction.Revert { pendingRevert = RevertTarget(file.path, staged = true, deleted = false) },
            FileAction.CopyPath { onCopyPath(file.path) }
        )
    )

    fun unstagedMenu(file: GitFileChange): FileMenu {
        val deleted = file.statusCode.firstOrNull() == 'D'
        return FileMenu(
            path = file.path,
            actions = listOf(
                FileAction.ViewDiff { onFileDiff(file.path) },
                if (deleted) FileAction.RestoreFile { pendingRevert = RevertTarget(file.path, staged = false, deleted = true) }
                else FileAction.Revert { pendingRevert = RevertTarget(file.path, staged = false, deleted = false) },
                FileAction.CopyPath { onCopyPath(file.path) }
            )
        )
    }

    val context = androidx.compose.ui.platform.LocalContext.current

    fun untrackedFileMenu(path: String): FileMenu {
        val ext = path.substringAfterLast('.', "").takeIf { it.isNotBlank() }
        return FileMenu(
            path = path,
            actions = buildList {
                add(FileAction.ViewDiff { onUntrackedDiff(path) })
                add(FileAction.Ignore(context.getString(R.string.git_ignore_file, path.substringAfterLast('/'))) { onAddToGitignore("/$path") })
                if (ext != null) {
                    add(FileAction.Ignore(context.getString(R.string.git_ignore_extension, ext)) { onAddToGitignore("*.$ext") })
                }
                add(FileAction.DeleteFile { pendingDelete = path })
                add(FileAction.CopyPath { onCopyPath(path) })
            }
        )
    }

    fun untrackedDirMenu(path: String) = FileMenu(
        path = path,
        actions = listOf(
            FileAction.Ignore(context.getString(R.string.git_ignore_dir, path.removeSuffix("/").substringAfterLast('/'))) {
                onAddToGitignore("/${path.removeSuffix("/")}/")
            },
            FileAction.DeleteDir { pendingDelete = path },
            FileAction.CopyPath { onCopyPath(path) }
        )
    )

    // 状态页可能包含上千个文件行：外层必须是懒加载列表，否则首帧会一次性组合全部行把主线程卡死。
    // 分组卡片外观靠逐行拼接实现（见 [FileGroupRow]），未跟踪目录的子文件展平进主列表——
    // LazyColumn 内嵌纵向 LazyColumn 会因无限高约束直接抛异常。
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, bottom = 70.dp)
    ) {
        item(key = "overview") { StatusOverview(status = s, clean = clean) }

        // 主操作：提交。有已暂存改动且已配置署名才可用。
        val commitEnabled = !busy && (s?.staged?.isNotEmpty() == true) && hasIdentity
        item(key = "commit") {
            Column(modifier = Modifier.padding(top = Spacing.md)) {
                FilledTonalButton(
                    onClick = onCommit,
                    enabled = commitEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.50f),
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                    )
                ) {
                    Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(
                        text = stringResource(R.string.git_commit_changes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (!hasIdentity) {
                    // 禁用原因提示：用户不知道按钮为什么不可点时给出指引；点一下直达「凭据与署名」页填写。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onNavigateToCredentials),
                        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.git_commit_needs_identity),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.git_commit_needs_identity_action),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        // 次级操作：暂存全部 / 储藏 / 拉取 / 推送。
        item(key = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                ActionButton(
                    label = stringResource(R.string.git_stage_all),
                    icon = FeatherIcons.Plus,
                    enabled = !busy && hasChanges,
                    onClick = onStageAll,
                    modifier = Modifier.weight(1f)
                )
                ActionButton(
                    label = stringResource(R.string.git_tab_stash),
                    icon = FeatherIcons.Archive,
                    enabled = !busy,
                    onClick = { showStashSheet = true },
                    modifier = Modifier.weight(1f)
                )
                ActionButton(
                    label = stringResource(R.string.git_pull),
                    icon = FeatherIcons.DownloadCloud,
                    enabled = !busy && hasRemote,
                    onClick = onPull,
                    modifier = Modifier.weight(1f)
                )
                ActionButton(
                    label = stringResource(R.string.git_push),
                    icon = FeatherIcons.UploadCloud,
                    enabled = !busy && hasRemote,
                    onClick = onPush,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        val ss = s
        if (ss == null || clean) {
            item(key = "clean") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 96.dp, bottom = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.git_status_clean),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            val activeOp = when {
                ss.pendingOperation != GitPendingOperation.NONE -> ss.pendingOperation
                ss.isMerging -> GitPendingOperation.MERGE
                else -> GitPendingOperation.NONE
            }
            val abortLabelRes = when (activeOp) {
                GitPendingOperation.REBASE -> R.string.git_action_abort_rebase
                GitPendingOperation.CHERRY_PICK -> R.string.git_action_abort_cherry_pick
                GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_action_abort_merge
            }
            // 存在冲突时高亮提示并列出冲突文件
            if (ss.conflicted.isNotEmpty()) {
                item(key = "conflicted-header") {
                    GroupHeaderWithAction(
                        title = stringResource(R.string.git_conflicted_count, ss.conflicted.size),
                        actionLabel = if (activeOp == GitPendingOperation.NONE) "" else stringResource(abortLabelRes),
                        actionEnabled = !busy && activeOp != GitPendingOperation.NONE,
                        onAction = { showAbortMergeConfirm = true }
                    )
                }
                itemsIndexed(ss.conflicted, key = { _, f -> "conflicted:${f.path}" }) { index, f ->
                    FileGroupRow(index = index, count = ss.conflicted.size) {
                        FileRow(
                            file = f,
                            actionIcon = FeatherIcons.Plus,
                            actionDesc = stringResource(R.string.git_stage),
                            onAction = { onStage(f.path) },
                            enabled = !busy,
                            onClick = { onFileDiff(f.path) },
                            onLongClick = { actionSheet = conflictedMenu(f) }
                        )
                    }
                }
            } else if (activeOp != GitPendingOperation.NONE) {
                val bannerTitleRes = when (activeOp) {
                    GitPendingOperation.REBASE -> R.string.git_rebase_pending_title
                    GitPendingOperation.CHERRY_PICK -> R.string.git_cherry_pick_pending_title
                    GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_merge_pending_title
                }
                val bannerHintRes = when (activeOp) {
                    GitPendingOperation.REBASE -> R.string.git_rebase_pending_hint
                    GitPendingOperation.CHERRY_PICK -> R.string.git_cherry_pick_pending_hint
                    GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_merge_pending_hint
                }
                item(key = "merging-banner") {
                    Surface(
                        color = MaterialTheme.semanticColors.warning.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(Radius.mdLarge),
                        border = BorderStroke(1.dp, MaterialTheme.semanticColors.warning.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth().padding(top = Spacing.md)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(bannerTitleRes),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.semanticColors.warning
                                )
                                Text(
                                    stringResource(bannerHintRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { showAbortMergeConfirm = true }, enabled = !busy) {
                                Text(stringResource(abortLabelRes), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            if (ss.staged.isNotEmpty()) {
                item(key = "staged-header") {
                    GroupHeaderWithAction(
                        title = stringResource(R.string.git_staged_count, ss.staged.size),
                        actionLabel = stringResource(R.string.git_action_unstage_all),
                        actionEnabled = !busy,
                        onAction = { showUnstageAllConfirm = true }
                    )
                }
                itemsIndexed(ss.staged, key = { _, f -> "staged:${f.path}" }) { index, f ->
                    FileGroupRow(index = index, count = ss.staged.size) {
                        FileRow(
                            file = f,
                            actionIcon = FeatherIcons.Minus,
                            actionDesc = stringResource(R.string.git_unstage),
                            onAction = { onUnstage(f.path) },
                            enabled = !busy,
                            onClick = { onStagedFileDiff(f.path) },
                            onLongClick = { actionSheet = stagedMenu(f) }
                        )
                    }
                }
            }
            if (ss.unstaged.isNotEmpty()) {
                item(key = "unstaged-header") {
                    GroupHeaderWithAction(
                        title = stringResource(R.string.git_modified_count, ss.unstaged.size),
                        actionLabel = stringResource(R.string.git_action_revert_all),
                        actionEnabled = !busy,
                        onAction = { showRevertAllConfirm = true }
                    )
                }
                itemsIndexed(ss.unstaged, key = { _, f -> "unstaged:${f.path}" }) { index, f ->
                    FileGroupRow(index = index, count = ss.unstaged.size) {
                        FileRow(
                            file = f,
                            actionIcon = FeatherIcons.Plus,
                            actionDesc = stringResource(R.string.git_stage),
                            onAction = { onStage(f.path) },
                            enabled = !busy,
                            onClick = { onFileDiff(f.path) },
                            onLongClick = { actionSheet = unstagedMenu(f) }
                        )
                    }
                }
            }
            if (ss.untracked.isNotEmpty()) {
                // 未跟踪项展平：目录行 + 展开后的子文件行，整组共用一张卡片（按首/中/末行取圆角）。
                val untrackedItems = buildList {
                    ss.untracked.forEach { path ->
                        if (path.endsWith("/")) {
                            add(UntrackedItem.Dir(path))
                            untrackedDirFiles[path]?.forEach { child -> add(UntrackedItem.Child(child, indent = true)) }
                        } else {
                            add(UntrackedItem.Child(path, indent = false))
                        }
                    }
                }
                item(key = "untracked-header") {
                    SectionHeader(stringResource(R.string.git_untracked_count, ss.untracked.size))
                }
                itemsIndexed(
                    untrackedItems,
                    key = { _, item ->
                        when (item) {
                            is UntrackedItem.Dir -> "untracked-dir:${item.path}"
                            is UntrackedItem.Child -> "untracked-file:${item.path}"
                        }
                    }
                ) { index, item ->
                    FileGroupRow(index = index, count = untrackedItems.size) {
                        when (item) {
                            is UntrackedItem.Dir -> {
                                val children = untrackedDirFiles[item.path]
                                UntrackedDirRow(
                                    path = item.path,
                                    childCount = children?.size,
                                    expanded = children != null,
                                    loading = untrackedDirLoading == item.path,
                                    enabled = !busy,
                                    onClick = { onToggleUntrackedDir(item.path) },
                                    onLongClick = { actionSheet = untrackedDirMenu(item.path) },
                                    onStage = { onStage(item.path) }
                                )
                            }
                            is UntrackedItem.Child -> FileRow(
                                file = GitFileChange(item.path, "?", staged = false),
                                actionIcon = FeatherIcons.Plus,
                                actionDesc = stringResource(R.string.git_stage),
                                onAction = { onStage(item.path) },
                                enabled = !busy,
                                indent = if (item.indent) Spacing.lg else 0.dp,
                                onClick = { onUntrackedDiff(item.path) },
                                onLongClick = { actionSheet = untrackedFileMenu(item.path) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showStashSheet) {
        StashBottomSheet(
            stashes = stashes,
            loading = stashesLoading,
            hasChanges = hasChanges,
            busy = busy,
            onDismiss = { showStashSheet = false },
            onSave = onStashSave,
            onPop = onStashPop,
            onApply = onStashApply,
            onDrop = { pendingDropStash = it },
            onClear = { showClearStashConfirm = true }
        )
    }

    if (showAbortMergeConfirm) {
        val op = status?.pendingOperation ?: GitPendingOperation.NONE
        val titleRes = when (op) {
            GitPendingOperation.REBASE -> R.string.git_action_abort_rebase
            GitPendingOperation.CHERRY_PICK -> R.string.git_action_abort_cherry_pick
            GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_action_abort_merge
        }
        val confirmRes = when (op) {
            GitPendingOperation.REBASE -> R.string.git_abort_rebase_confirm
            GitPendingOperation.CHERRY_PICK -> R.string.git_abort_cherry_pick_confirm
            GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_abort_merge_confirm
        }
        AlertDialog(
            onDismissRequest = { showAbortMergeConfirm = false },
            title = { Text(stringResource(titleRes)) },
            text = { Text(stringResource(confirmRes)) },
            confirmButton = {
                TextButton(onClick = {
                    showAbortMergeConfirm = false
                    onAbortMerge()
                }) { Text(stringResource(titleRes), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showAbortMergeConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingDropStash?.let { index ->
        AlertDialog(
            onDismissRequest = { pendingDropStash = null },
            title = { Text(stringResource(R.string.git_stash_drop)) },
            text = { Text(stringResource(R.string.git_stash_drop_confirm, index)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDropStash = null
                    onStashDrop(index)
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDropStash = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showClearStashConfirm) {
        AlertDialog(
            onDismissRequest = { showClearStashConfirm = false },
            title = { Text(stringResource(R.string.git_stash_clear)) },
            text = { Text(stringResource(R.string.git_stash_clear_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showClearStashConfirm = false
                    onStashClear()
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearStashConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    actionSheet?.let { menu ->
        FileActionSheet(menu = menu, onDismiss = { actionSheet = null })
    }

    pendingRevert?.let { target ->
        val titleRes = if (target.deleted) R.string.git_action_restore_file else R.string.git_action_revert
        AlertDialog(
            onDismissRequest = { pendingRevert = null },
            title = { Text(stringResource(titleRes)) },
            text = {
                Text(
                    when {
                        target.deleted -> stringResource(R.string.git_restore_file_confirm, target.path)
                        target.staged -> stringResource(R.string.git_revert_confirm_head, target.path)
                        else -> stringResource(R.string.git_revert_confirm_worktree, target.path)
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRevert = null
                    onRevert(target.path, target.staged)
                }) {
                    Text(
                        text = stringResource(titleRes),
                        color = if (target.deleted) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRevert = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingDelete?.let { path ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = {
                Text(
                    stringResource(
                        if (path.endsWith("/")) R.string.git_action_delete_dir else R.string.git_action_delete_file
                    )
                )
            },
            text = { Text(stringResource(R.string.git_delete_untracked_confirm, path)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDeleteUntracked(path)
                }) { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    pendingConflict?.let { target ->
        val actionRes =
            if (target.useOurs) R.string.git_action_use_ours else R.string.git_action_use_theirs
        AlertDialog(
            onDismissRequest = { pendingConflict = null },
            title = { Text(stringResource(actionRes)) },
            text = {
                Text(
                    stringResource(
                        if (target.useOurs) R.string.git_use_ours_confirm else R.string.git_use_theirs_confirm,
                        target.path
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingConflict = null
                    if (target.useOurs) onUseOurs(target.path) else onUseTheirs(target.path)
                }) {
                    Text(stringResource(actionRes))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConflict = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showRevertAllConfirm) {
        AlertDialog(
            onDismissRequest = { showRevertAllConfirm = false },
            title = { Text(stringResource(R.string.git_action_revert_all)) },
            text = { Text(stringResource(R.string.git_revert_all_confirm, status?.unstaged?.size ?: 0)) },
            confirmButton = {
                TextButton(onClick = {
                    showRevertAllConfirm = false
                    onRevertAll()
                }) {
                    Text(stringResource(R.string.git_action_revert_all), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevertAllConfirm = false }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }

    if (showUnstageAllConfirm) {
        AlertDialog(
            onDismissRequest = { showUnstageAllConfirm = false },
            title = { Text(stringResource(R.string.git_action_unstage_all)) },
            text = { Text(stringResource(R.string.git_unstage_all_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showUnstageAllConfirm = false
                    onUnstageAll()
                }) { Text(stringResource(R.string.git_action_unstage_all)) }
            },
            dismissButton = {
                TextButton(onClick = { showUnstageAllConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}
/**
 * 待确认的回退目标。[staged] 为 true 表示连已暂存内容一起还原到上次提交；
 * [deleted] 只影响文案——文件已被删时这个操作实际是把它取回而非丢改动。
 */
private data class RevertTarget(val path: String, val staged: Boolean, val deleted: Boolean)

/** 待确认的冲突解决目标：[useOurs] 为 true 表示用当前分支版本覆盖，否则采用对方版本。 */
private data class ConflictTarget(val path: String, val useOurs: Boolean)
