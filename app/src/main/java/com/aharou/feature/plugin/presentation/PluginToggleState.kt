package com.aharou.feature.plugin.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginStatus

@Composable
internal fun PluginToggleSwitch(
    plugin: InstalledPlugin?,
    target: Boolean?,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val available = plugin == null || plugin.status == PluginStatus.OK
    val checked = target ?: (plugin?.record?.enabled == true && available)
    Box(contentAlignment = Alignment.Center) {
        AppSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled && available && target == null
        )
        if (target != null) {
            CircularProgressIndicator(
                modifier = Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
                    .size(Spacing.xl),
                strokeWidth = 2.dp
            )
        }
    }
}
