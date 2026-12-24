package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.agent.domain.permission.DisabledBuiltinTools
import com.aharou.feature.agent.domain.permission.PermissionRule
import compose.icons.FeatherIcons
import compose.icons.feathericons.XCircle
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BuiltinToolPicker(
    path: String?,
    rules: List<PermissionRule>,
    toolNames: () -> List<String>,
    onDisable: suspend (String?, String, Boolean) -> Boolean
) {
    var open by remember(path) { mutableStateOf(false) }
    val label = stringResource(R.string.perm_deny) + " · " + stringResource(R.string.perm_entire_tool)
    SettingsRow(icon = FeatherIcons.XCircle, title = label, onClick = { open = true })
    if (!open) return
    val names = remember(path) { toolNames().filter(DisabledBuiltinTools::canDisable).sorted() }
    val disabled = DisabledBuiltinTools.names(rules)
    val scope = rememberCoroutineScope()
    var saving by remember(path) { mutableStateOf<String?>(null) }
    var failed by remember(path) { mutableStateOf(false) }
    AdaptiveModalBottomSheet(onDismissRequest = { open = false }) {
        Text(label, Modifier.padding(Spacing.lg), style = MaterialTheme.typography.titleMedium)
        if (failed) Text(stringResource(R.string.rules_save_failed), Modifier.padding(horizontal = Spacing.lg), color = MaterialTheme.colorScheme.error)
        LazyColumn(Modifier.fillMaxWidth()) {
            items(names, key = { it }) { name ->
                val checked = name in disabled
                SettingsRow(title = name, trailing = {
                    AppSwitch(checked = checked, enabled = saving == null, onCheckedChange = { value ->
                        if (saving == null) {
                            saving = name
                            scope.launch {
                                try {
                                    failed = !onDisable(path, name, value)
                                } finally {
                                    saving = null
                                }
                            }
                        }
                    })
                })
            }
        }
    }
}
