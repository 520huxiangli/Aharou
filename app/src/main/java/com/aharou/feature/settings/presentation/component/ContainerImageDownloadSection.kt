package com.aharou.feature.settings.presentation.component

import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import com.aharou.core.ui.AdaptiveModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.BatchDeleteConfirmDialog
import com.aharou.core.ui.SelectionAction
import com.aharou.core.ui.SelectionActionBar
import com.aharou.core.ui.SwipeToDeleteRow
import com.aharou.core.ui.rememberListSelectionState
import com.aharou.feature.agent.domain.container.ContainerImageCatalog
import com.aharou.feature.agent.domain.container.sizeBytesFor
import com.aharou.feature.agent.domain.container.ContainerImageEntry
import com.aharou.feature.agent.domain.container.ContainerImageEolStatus
import com.aharou.feature.agent.domain.container.hasNewerVersion
import com.aharou.feature.settings.data.repository.DownloadedImageRecord
import com.aharou.feature.settings.presentation.ContainerImageDownloadUiState
import compose.icons.FeatherIcons
import compose.icons.feathericons.CheckSquare
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Trash2
import java.io.File
import kotlinx.coroutines.launch

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** 发行版 logo（与容器与镜像页一致的图标风格）；未识别返回 null（调用方回退通用图标）。 */
@Composable
private fun distroLogo(distro: String): Painter? = when (distro) {
    "alpine" -> painterResource(R.drawable.logo_alpine)
    "ubuntu" -> painterResource(R.drawable.logo_ubuntu)
    "debian" -> painterResource(R.drawable.logo_debian)
    "centos" -> painterResource(R.drawable.logo_centos)
    "arch" -> painterResource(R.drawable.logo_arch)
    "manjaro" -> painterResource(R.drawable.logo_manjaro)
    else -> null
}

/** 行内小标签（支持状态、已下载共用一套视觉：淡色底 + 语义色字）。 */
@Composable
private fun ImageTag(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color
        )
    }
}

/**
 * 支持状态标签（见 [ContainerImageEolStatus]）：仅在常规支持期已近或已过时显示，
 * 「支持中」「无数据」不出标签——正常条目不该被加噪音。配色只用主题语义色：
 * 即将到期用 warning，常规支持已结束（含只剩延伸支持）用 error。
 */
@Composable
private fun EolStatusTag(entry: ContainerImageEntry, modifier: Modifier = Modifier) {
    val (labelRes, color) = when (entry.eolStatus()) {
        ContainerImageEolStatus.ENDING_SOON ->
            R.string.container_image_eol_ending_soon to MaterialTheme.semanticColors.warning
        ContainerImageEolStatus.EXTENDED_ONLY ->
            R.string.container_image_eol_extended_only to MaterialTheme.colorScheme.error
        ContainerImageEolStatus.END_OF_LIFE ->
            R.string.container_image_eol_end_of_life to MaterialTheme.colorScheme.error
        ContainerImageEolStatus.SUPPORTED, ContainerImageEolStatus.NO_DATA -> return
    }
    ImageTag(text = stringResource(labelRes), color = color, modifier = modifier)
}

/**
 * 下载镜像页：从内置目录（assets/container-images.json）列出可下载镜像。
 * 行样式与「容器与镜像」一致：左侧发行版图标 + 名称/简介 + 右箭头；点击行弹出详情弹窗；
 * 已下载的行可左滑删除（删文件+记录）。下载源在页面右上角底部弹窗切换；
 * 下载异步进行，关闭弹窗后行内继续显示进度；「导入」把镜像加入容器列表，可重复导入。
 */
@Composable
internal fun ContainerImageDownloadSection(
    catalog: List<ContainerImageEntry>,
    state: ContainerImageDownloadUiState,
    downloadedImages: Map<String, DownloadedImageRecord>,
    sourceUnavailableIds: Set<String>,
    selectedSourceName: String,
    selectedSourceId: String,
    onDownload: (ContainerImageEntry) -> Unit,
    onCancel: () -> Unit,
    onImport: (String, String) -> Unit,
    onDelete: (String) -> Unit
) {
    val context = LocalContext.current
    var detailEntry by remember { mutableStateOf<ContainerImageEntry?>(null) }
    var deleteEntry by remember { mutableStateOf<ContainerImageEntry?>(null) }
    // 只显示当前源下可用的镜像；切源后列表自动过滤
    val visibleCatalog = catalog.filter { it.id !in sourceUnavailableIds }
    // 只有已下载且文件真在的行可删，也只有它们能参与多选；行内复用这份集合，免得每行重复 stat。
    // 每次重组都 stat 一遍整个目录既贵也无意义：目录项与已下载记录不变时结果就不会变。
    val downloadedIdSet = remember(downloadedImages, visibleCatalog) {
        visibleCatalog
            .filter { entry -> downloadedImages[entry.id]?.let { File(Uri.parse(it.fileUri).path ?: "").exists() } == true }
            .map { it.id }
            .toSet()
    }
    val settingsViewModel = rememberSettingsViewModel()
    val selection = rememberListSelectionState()
    LaunchedEffect(downloadedIdSet) { selection.retain(downloadedIdSet) }
    var showBatchDelete by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    // 长按的可能是列表深处的行，进多选后滚回顶部，否则看不到操作栏
    LaunchedEffect(selection.selectionMode) {
        if (selection.selectionMode) scrollState.animateScrollTo(0)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl)
    ) {
        // 删除被拒时留一行可见提示：只靠日志的话用户看到的是「点了没反应」。
        val deleteBlocked by settingsViewModel.containerImageDeleteBlocked.collectAsStateWithLifecycle()
        if (deleteBlocked != null) {
            Text(
                text = deleteBlocked.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            TextButton(onClick = { settingsViewModel.clearContainerImageDeleteBlocked() }) {
                Text(stringResource(R.string.common_ok))
            }
        }
        if (selection.selectionMode) {
            SelectionActionBar(
                selectedCount = selection.selectedCount,
                allSelected = selection.isAllSelected(downloadedIdSet),
                onToggleSelectAll = { selection.toggleSelectAll(downloadedIdSet) },
                onExit = { selection.exit() },
                modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.xs),
                actions = listOf(
                    SelectionAction(
                        icon = FeatherIcons.Trash2,
                        label = stringResource(R.string.common_delete),
                        onClick = { showBatchDelete = true },
                        destructive = true
                    )
                )
            )
        } else if (downloadedIdSet.isNotEmpty()) {
            // 长按也能进多选，但不是可发现的入口；再给一个显式按钮，与其它列表一致
            Row(
                modifier = Modifier.fillMaxWidth(),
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
        SettingsGroupHeader(text = stringResource(R.string.container_download_image))
        if (visibleCatalog.isEmpty()) {
            SettingsGroup {
                Text(
                    text = stringResource(R.string.container_download_list_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(Spacing.lg)
                )
            }
        } else {
            SettingsGroup {
                visibleCatalog.forEachIndexed { index, entry ->
                    if (index > 0) SettingsDivider()
                    val record = downloadedImages[entry.id]
                    DownloadImageRow(
                        entry = entry,
                        state = state,
                        isDownloaded = entry.id in downloadedIdSet,
                        hasNewerVersion = hasNewerVersion(record?.version, entry.version),
                        onOpenDetail = { detailEntry = entry },
                        onDelete = { deleteEntry = entry },
                        selectionMode = selection.selectionMode,
                        selected = selection.isSelected(entry.id),
                        onToggleSelect = { selection.toggle(entry.id) },
                        // 长按进多选并当场选中这一行；未下载的行不接，否则会选中一个删不掉、也不在候选里的 id
                        onLongClick = if (entry.id in downloadedIdSet) {
                            {
                                selection.enterSelectionMode()
                                selection.select(entry.id)
                            }
                        } else {
                            null
                        }
                    )
                }
            }
        }
    }

    detailEntry?.let { entry ->
        ImageDetailSheet(
            entry = entry,
            state = state,
            record = downloadedImages[entry.id],
            hasNewerVersion = hasNewerVersion(downloadedImages[entry.id]?.version, entry.version),
            sourceUnavailable = entry.id in sourceUnavailableIds,
            sourceName = selectedSourceName,
            sourceId = selectedSourceId,
            onDownload = { onDownload(entry) },
            onCancel = onCancel,
            onImport = { fileUri ->
                onImport(entry.id, fileUri)
                Toast.makeText(
                    context,
                    context.getString(R.string.container_download_imported_toast),
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDismiss = { detailEntry = null }
        )
    }

    if (showBatchDelete) {
        val targets = selection.selectedIds.toList()
        BatchDeleteConfirmDialog(
            title = stringResource(R.string.common_delete),
            message = stringResource(R.string.common_batch_delete_confirm, targets.size),
            onConfirm = {
                showBatchDelete = false
                selection.exit()
                // 记录一次写回：逐条删会让 DataStore 每条发射一次、列表跟着刷 N 遍
                settingsViewModel.deleteDownloadedImages(targets)
            },
            onDismiss = { showBatchDelete = false }
        )
    }

    deleteEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteEntry = null },
            title = { Text(stringResource(R.string.container_download_delete_title)) },
            text = { Text(stringResource(R.string.container_download_delete_confirm, entry.displayLabel())) },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(entry.id)
                    deleteEntry = null
                }) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteEntry = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

/** 列表行：图标 + 名称（已下载带徽章）/简介（下载中显示进度条）+ 右箭头；所有行可左滑，未下载时删除按钮禁用。 */
@Composable
private fun DownloadImageRow(
    entry: ContainerImageEntry,
    state: ContainerImageDownloadUiState,
    isDownloaded: Boolean,
    hasNewerVersion: Boolean,
    onOpenDetail: () -> Unit,
    onDelete: () -> Unit,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onLongClick: (() -> Unit)? = null
) {
    val light = MaterialTheme.colorScheme.background.luminance() > 0.5f

    val downloading = state as? ContainerImageDownloadUiState.Downloading

    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onOpenDetail,
        onLongClick = onLongClick,
        deleteEnabled = isDownloaded,
        selectionMode = selectionMode,
        selected = selected,
        onToggleSelect = onToggleSelect,
        selectable = isDownloaded
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 左侧发行版图标
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                val logo = distroLogo(entry.distro)
                if (logo != null) {
                    Icon(
                        painter = logo,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                } else {
                    Icon(
                        imageVector = FeatherIcons.HardDrive,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // 名称 + 简介（下载中显示进度条）
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.displayLabel(),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    EolStatusTag(entry, Modifier.padding(start = 6.dp))
                    if (isDownloaded) {
                        ImageTag(
                            text = stringResource(
                                if (hasNewerVersion) {
                                    R.string.container_download_newer_available
                                } else {
                                    R.string.container_download_done
                                }
                            ),
                            color = if (hasNewerVersion) {
                                MaterialTheme.semanticColors.warning
                            } else {
                                MaterialTheme.semanticColors.success
                            },
                            modifier = Modifier.padding(start = 6.dp)
                        )
                    }
                }
                downloading?.takeIf { it.entryId == entry.id }?.let { d ->
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (d.totalBytes > 0) {
                                (d.bytesRead.toFloat() / d.totalBytes).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = buildString {
                            append(formatBytes(d.bytesRead))
                            append(" / ")
                            append(if (d.totalBytes > 0) formatBytes(d.totalBytes) else "?")
                            if (d.bytesPerSec > 0) append(" · ${formatBytes(d.bytesPerSec)}/s")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                } ?: run {
                    Text(
                        text = entry.description.ifBlank { if (isDownloaded) stringResource(R.string.container_download_done) else "" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }

            // 右侧箭头
            Icon(
                imageVector = FeatherIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/** 镜像详情底部弹窗：信息 + 下载/进度/导入操作区。关闭弹窗不影响后台下载。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImageDetailSheet(
    entry: ContainerImageEntry,
    state: ContainerImageDownloadUiState,
    record: DownloadedImageRecord?,
    hasNewerVersion: Boolean,
    sourceUnavailable: Boolean,
    sourceName: String,
    sourceId: String,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onImport: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState()
    val fileExists = record?.let { File(Uri.parse(it.fileUri).path ?: "").exists() } == true
    val isDownloaded = record != null && fileExists
    val downloading = state as? ContainerImageDownloadUiState.Downloading
    val isDownloading = downloading?.entryId == entry.id
    val error = (state as? ContainerImageDownloadUiState.Error)?.takeIf { it.entryId == entry.id }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    val logo = distroLogo(entry.distro)
                    if (logo != null) {
                        Icon(
                            painter = logo,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                    } else {
                        Icon(
                            imageVector = FeatherIcons.HardDrive,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = entry.displayLabel(),
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        EolStatusTag(entry, Modifier.padding(start = 6.dp))
                    }
                    if (isDownloaded) {
                        Text(
                            text = stringResource(
                                if (hasNewerVersion) {
                                    R.string.container_download_newer_available
                                } else {
                                    R.string.container_download_done
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (hasNewerVersion) {
                                MaterialTheme.semanticColors.warning
                            } else {
                                MaterialTheme.semanticColors.success
                            }
                        )
                    }
                }
            }

            if (entry.description.isNotBlank()) {
                Text(
                    text = entry.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = Spacing.md)
                )
            }

            Column(modifier = Modifier.padding(top = Spacing.md), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
                val imageSize = entry.sizeBytesFor(ContainerImageCatalog.CURRENT_ABI, sourceId)
                if (imageSize > 0) {
                    Text(
                        text = stringResource(R.string.container_download_size, formatBytes(imageSize)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = stringResource(R.string.container_download_architecture, Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.container_download_current_source, sourceName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            when {
                isDownloading -> {
                    val d = downloading
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = buildString {
                                    append(formatBytes(d.bytesRead))
                                    append(" / ")
                                    append(if (d.totalBytes > 0) formatBytes(d.totalBytes) else "?")
                                    if (d.bytesPerSec > 0) append(" · ${formatBytes(d.bytesPerSec)}/s")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onCancel) {
                                Text(stringResource(R.string.container_download_cancel))
                            }
                        }
                        LinearProgressIndicator(
                            progress = {
                                if (d.totalBytes > 0) {
                                    (d.bytesRead.toFloat() / d.totalBytes).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                isDownloaded -> {
                    Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = onDownload,
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.container_download_redownload))
                        }
                        Button(
                            onClick = { onImport(record!!.fileUri) },
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.container_download_import))
                        }
                    }
                }
                error != null -> {
                    Column {
                        Text(
                            text = stringResource(R.string.container_download_failed, error.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        Button(
                            onClick = onDownload,
                            modifier = Modifier.fillMaxWidth().height(44.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(stringResource(R.string.container_download_redownload))
                        }
                    }
                }
                else -> {
                    if (sourceUnavailable) {
                        Text(
                            text = stringResource(R.string.container_download_source_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Button(
                        onClick = onDownload,
                        enabled = !sourceUnavailable,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.container_download_start))
                    }
                }
            }
        }
    }
}
