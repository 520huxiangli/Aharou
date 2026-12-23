package com.aharou.feature.settings.presentation.component

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.SwipeToDeleteRow
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.RootfsSource
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.presentation.ContainerResetUiState
import com.aharou.feature.workspace.domain.model.RemoteConnection
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.Edit3
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Server
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 容器镜像二级页：列表单选/编辑/重置/左滑删除；按 [ContainerProfile.mode] 切执行模式（本地 PRoot、远程 SSH）。
 */
@Composable
internal fun ContainerSection(
    profiles: List<ContainerProfile>,
    activeProfileId: String,
    defaultContainerId: String = ContainerProfile.BUILTIN_ID,
    osMap: Map<String, String> = emptyMap(),
    showAddSheetExternal: Boolean = false,
    onDismissAddSheet: () -> Unit = {},
    onSelect: (String) -> Unit,
    onSetDefaultContainer: (String) -> Unit = {},
    onSaveCustom: (ContainerProfile) -> Unit,
    onEditCustom: (ContainerProfile) -> Unit,
    onDeleteProfile: (ContainerProfile) -> Unit,
    onStopAllAndCloseTerminal: suspend () -> Unit = {},
    onResetProfile: (ContainerProfile) -> Unit = {},
    /** 非 null 说明正在重置，界面弹不可取消的进度框直到删完。 */
    resetState: ContainerResetUiState? = null,
    onRestoreBuiltin: () -> Unit = {},
    remoteConnections: List<RemoteConnection> = emptyList(),
    onReorder: (fromIndex: Int, toIndex: Int) -> Unit = { _, _ -> }, onOpenSources: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showAddSheetInternal by remember { mutableStateOf(false) }
    val showAddSheet = showAddSheetInternal || showAddSheetExternal
    var editingProfile by remember { mutableStateOf<ContainerProfile?>(null) }
    var deletingProfile by remember { mutableStateOf<ContainerProfile?>(null) }
    var pendingSwitch by remember { mutableStateOf<ContainerProfile?>(null) }
    var pendingReset by remember { mutableStateOf<ContainerProfile?>(null) }
    var stopping by remember { mutableStateOf(false) }
    fun afterStop(action: () -> Unit) {
        if (stopping) return
        stopping = true
        scope.launch {
            try {
                onStopAllAndCloseTerminal()
                action()
            } finally {
                stopping = false
            }
        }
    }

    if (profiles.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(Spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = stringResource(R.string.container_empty),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.container_empty_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xs, bottom = Spacing.lg)
            )
            Button(onClick = onRestoreBuiltin) {
                Text(stringResource(R.string.container_restore_builtin))
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            ContainerSourcesEntry(onOpenSources)
            SettingsGroup {
                ReorderableCardList(
                    items = profiles,
                    onSettle = onReorder,
                    dragHandleLabel = stringResource(R.string.container_sort_long_press)
                ) { profile, dragHandle ->
                    ContainerRow(
                        profile = profile,
                        active = profile.id == activeProfileId,
                        defaultContainerId = defaultContainerId,
                        osId = osMap[profile.id],
                        subtitle = profileSubtitle(context, profile, remoteConnections),
                        onSelect = { if (profile.id != activeProfileId) pendingSwitch = profile },
                        onEdit = { editingProfile = profile },
                        onDelete = { deletingProfile = profile },
                        dragModifier = dragHandle
                    )
                }
            }
            ContainerGradleHeapSection()
            ContainerEnvRedactionSection()
            ContainerSeccompSection()
            ContainerWorkspaceProfilesSection()
            // 容器出问题时用户往往只看到一句「命令失败」，一键体检把真实原因摆出来。
            ContainerHealthSection()
        }
    }

    if (showAddSheet) {
        ProfileEditSheet(
            initial = null,
            defaultContainerId = defaultContainerId,
            remoteConnections = remoteConnections,
            onDismiss = {
                showAddSheetInternal = false
                onDismissAddSheet()
            },
            onConfirm = { profile, setDefault ->
                val id = "custom-${System.currentTimeMillis()}"
                val final = if (profile.mode == ExecutionMode.REMOTE_SSH) {
                    profile.copy(id = id, name = profile.name.ifBlank { context.getString(R.string.container_remote_ssh) })
                } else {
                    profile.copy(id = id, name = profile.name.ifBlank { context.getString(R.string.container_custom_image) })
                }
                onSaveCustom(final)
                if (setDefault) onSetDefaultContainer(final.id)
                showAddSheetInternal = false
                onDismissAddSheet()
            }
        )
    }

    editingProfile?.let { editing ->
        ProfileEditSheet(
            initial = editing,
            defaultContainerId = defaultContainerId,
            remoteConnections = remoteConnections,
            onDismiss = { editingProfile = null },
            onReset = { pendingReset = editing },
            onConfirm = { profile, setDefault ->
                onEditCustom(profile.copy(id = editing.id))
                // 本地镜像才可作默认容器；关闭默认时若原本就是默认则回退内置 Alpine。
                if (profile.mode == ExecutionMode.LOCAL_PROOT) {
                    if (setDefault) {
                        onSetDefaultContainer(editing.id)
                    } else if (editing.id == defaultContainerId) {
                        onSetDefaultContainer(ContainerProfile.BUILTIN_ID)
                    }
                }
                editingProfile = null
            }
        )
    }

    deletingProfile?.let { deleting ->
        AlertDialog(
            onDismissRequest = { deletingProfile = null },
            title = { Text(stringResource(R.string.container_delete_config)) },
            text = { Text(stringResource(R.string.container_delete_confirm, deleting.name, deleteHint(context, deleting))) },
            confirmButton = {
                TextButton(enabled = !stopping, onClick = {
                    val target = deleting
                    deletingProfile = null
                    fun remove() {
                        scope.launch(Dispatchers.IO) { deleteImageCopy(target) }
                        onDeleteProfile(target)
                    }
                    if (target.id == activeProfileId) afterStop(::remove) else remove()
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = { TextButton(onClick = { deletingProfile = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    pendingSwitch?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingSwitch = null },
            title = { Text(stringResource(R.string.container_switch_image)) },
            text = { Text(stringResource(R.string.container_switch_confirm, target.name)) },
            confirmButton = {
                TextButton(enabled = !stopping, onClick = {
                    pendingSwitch = null
                    afterStop { onSelect(target.id) }
                }) { Text(stringResource(R.string.common_switch)) }
            },
            dismissButton = { TextButton(onClick = { pendingSwitch = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    pendingReset?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingReset = null },
            title = { Text(stringResource(R.string.container_reset_title)) },
            text = { Text(stringResource(R.string.container_reset_confirm, target.name)) },
            confirmButton = {
                TextButton(enabled = !stopping, onClick = {
                    pendingReset = null
                    if (editingProfile?.id == target.id) editingProfile = null
                    afterStop { onResetProfile(target) }
                }) { Text(stringResource(R.string.container_reset)) }
            },
            dismissButton = { TextButton(onClick = { pendingReset = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }

    // 大容器删一遍要几十秒：删完前用不可取消的进度框占住界面，避免用户以为卡住或重复点。
    resetState?.let { state ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.container_resetting_title)) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Spacing.md))
                    Text(stringResource(R.string.container_resetting_message, state.name, state.deleted))
                }
            },
            confirmButton = {}
        )
    }
}
/** 删除确认的补充说明：内置可恢复、自定义本地清 rootfs、远程 SSH 无额外说明。 */
private fun deleteHint(context: Context, profile: ContainerProfile): String = when {
    profile.isBuiltin -> context.getString(R.string.container_builtin_restorable)
    profile.mode == ExecutionMode.REMOTE_SSH -> ""
    else -> context.getString(R.string.container_rootfs_will_be_cleared)
}

/** 系统 logo 映射：已识别的系统返回对应单色图标，未知/未识别返回 null（调用方回退通用图标）。 */
@Composable
private fun osLogo(osId: String?): Painter? = when (osId) {
    "alpine" -> painterResource(R.drawable.logo_alpine)
    "centos" -> painterResource(R.drawable.logo_centos)
    "ubuntu" -> painterResource(R.drawable.logo_ubuntu)
    "debian" -> painterResource(R.drawable.logo_debian)
    "archarm" -> painterResource(R.drawable.logo_arch)
    "manjaro-arm" -> painterResource(R.drawable.logo_manjaro)
    else -> null
}

/**
 * 单个容器行：分组内白底行，左侧图标方块 + 名称（内置带徽章）/副标题，右侧选中勾选 + 编辑/重置按钮，左滑删除。
 * 行主体点击切换镜像（未选中时弹确认）；[dragModifier] 为长按拖动排序手柄，只挂中间名称区，避开左滑手势。
 */
@Composable
private fun ContainerRow(
    profile: ContainerProfile,
    active: Boolean,
    defaultContainerId: String = ContainerProfile.BUILTIN_ID,
    osId: String?,
    subtitle: String,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    dragModifier: Modifier = Modifier
) {
    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onSelect
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 左侧图标方块
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp)
                    )
            ) {
                val osIcon = osLogo(osId)
                if (osIcon != null) {
                    Icon(
                        painter = osIcon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(22.dp)
                            .align(Alignment.Center)
                    )
                } else {
                    Icon(
                        imageVector = if (profile.mode == ExecutionMode.REMOTE_SSH) FeatherIcons.Server else FeatherIcons.HardDrive,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(22.dp)
                            .align(Alignment.Center)
                    )
                }
            }

            Spacer(modifier = Modifier.width(Spacing.md))

            // 中间：名称（内置徽章）+ 副标题；长按此区域可拖拽排序
            Column(modifier = Modifier.weight(1f).then(dragModifier)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Normal,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (profile.isBuiltin) {
                        Spacer(modifier = Modifier.width(Spacing.xs))
                        SourceBadge(
                            text = stringResource(R.string.container_builtin_badge),
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else if (profile.mode == ExecutionMode.REMOTE_SSH) {
                        Spacer(modifier = Modifier.width(Spacing.xs))
                        SourceBadge(
                            text = stringResource(R.string.container_ssh_badge),
                            color = MaterialTheme.colorScheme.secondary
                        )
                    } else {
                        Spacer(modifier = Modifier.width(Spacing.xs))
                        SourceBadge(
                            text = stringResource(R.string.container_custom_badge),
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    if (profile.id == defaultContainerId) {
                        Spacer(modifier = Modifier.width(Spacing.xs))
                        SourceBadge(
                            text = stringResource(R.string.container_default_badge),
                            color = MaterialTheme.semanticColors.warning
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }

            // 选中勾选
            if (active) {
                Spacer(modifier = Modifier.width(Spacing.sm))
                Icon(
                    imageVector = FeatherIcons.Check,
                    contentDescription = stringResource(R.string.container_active),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }

            // 编辑入口（所有容器）：行尾铅笔，点击进入编辑弹窗（行主体点击是切换）
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = FeatherIcons.Edit3,
                    contentDescription = stringResource(R.string.common_edit),
                    tint = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** 来源徽章：主题色浅底胶囊小字，按来源类型传入不同颜色。 */
@Composable
private fun SourceBadge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.pill))
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

/** 镜像列表项副标题：本地镜像（内置/自定义）统一显示生效 shell，不区分来源；远程 SSH 显示通道名。 */
private fun profileSubtitle(context: Context, profile: ContainerProfile, connections: List<RemoteConnection>): String {
    if (profile.mode == ExecutionMode.REMOTE_SSH) {
        val ssh = profile.rootfsSource as? RootfsSource.RemoteSsh
        val connName = ssh?.connectionId?.let { cid -> connections.firstOrNull { it.id == cid }?.name }
        return connName ?: context.getString(R.string.container_channel_deleted)
    }
    val shellDesc = profile.shellPath?.ifBlank { null } ?: "/bin/sh"
    return context.getString(R.string.container_shell_desc, shellDesc)
}
