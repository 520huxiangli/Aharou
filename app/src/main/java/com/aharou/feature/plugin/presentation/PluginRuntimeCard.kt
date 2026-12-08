package com.aharou.feature.plugin.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.runtime.PluginRuntimeProcessStatus
import com.aharou.feature.plugin.runtime.PluginRuntimeStatus
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.settings.presentation.component.SettingsGroup
import com.aharou.feature.settings.presentation.component.SettingsGroupHeader
import com.aharou.feature.settings.presentation.component.SettingsRow
import compose.icons.FeatherIcons
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.Cpu

/**
 * 插件详情页的运行时卡片：进程状态、常驻标记、容器环境与最近错误，并提供重启入口。
 *
 * 状态由 [PluginsViewModel] 转出（PluginRuntimeManager 的只读快照）；重启复用既有的 closePlugin，
 * 进程在下次工具/hook 调用时按需重新拉起，这里不另造启动流程。
 */
@Composable
internal fun PluginRuntimeCard(
    plugin: InstalledPlugin,
    processStatus: PluginRuntimeProcessStatus?,
    containerStatus: PluginRuntimeStatus?,
    onRefreshContainer: () -> Unit,
    onRestart: () -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // 容器可能在终端里刚装好或刚初始化完，回到前台时重新检测一次。
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onRefreshContainer()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val running = processStatus?.running == true
    // 进程还没起来时按清单判断是否声明常驻，避免未运行时也显示「按需启动」。
    val resident = processStatus?.resident ?: (plugin.content.runtime?.resident == true)

    SettingsGroupHeader(text = stringResource(R.string.plugins_runtime_section))
    SettingsGroup {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.plugins_runtime_process),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        if (running) R.string.plugins_runtime_running else R.string.plugins_runtime_stopped
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (running) {
                        MaterialTheme.semanticColors.success
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = stringResource(
                        if (resident) R.string.plugins_runtime_resident else R.string.plugins_runtime_on_demand
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = onRestart, enabled = plugin.isActive) {
                Text(stringResource(R.string.plugins_runtime_restart))
            }
        }

        SettingsDivider()

        SettingsRow(
            icon = FeatherIcons.Cpu,
            title = stringResource(R.string.plugins_runtime_container),
            subtitle = containerHint(containerStatus),
            onClick = onRefreshContainer,
            trailing = {
                Text(
                    text = containerStatusLabel(containerStatus),
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (containerStatus) {
                        PluginRuntimeStatus.READY -> MaterialTheme.semanticColors.success
                        PluginRuntimeStatus.NOT_INITIALIZED -> MaterialTheme.semanticColors.warning
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        )

        processStatus?.lastError?.let { error ->
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.AlertCircle,
                title = stringResource(R.string.plugins_runtime_last_error),
                subtitle = error
            )
        }
    }
}

@Composable
private fun containerStatusLabel(status: PluginRuntimeStatus?): String = stringResource(
    when (status) {
        PluginRuntimeStatus.READY -> R.string.plugins_runtime_container_ready
        PluginRuntimeStatus.NOT_INITIALIZED -> R.string.plugins_runtime_container_uninitialized
        PluginRuntimeStatus.NOT_INSTALLED -> R.string.plugins_runtime_container_missing
        null -> R.string.plugins_runtime_container_checking
    }
)

@Composable
private fun containerHint(status: PluginRuntimeStatus?): String? = when (status) {
    PluginRuntimeStatus.NOT_INITIALIZED -> stringResource(R.string.plugins_runtime_hint_uninitialized)
    PluginRuntimeStatus.NOT_INSTALLED -> stringResource(R.string.plugins_runtime_hint_missing)
    else -> null
}
