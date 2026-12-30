package com.aharou.feature.agent.presentation.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.ExpandableChevronIcon
import com.aharou.core.util.ExternalUrlPolicy
import com.aharou.feature.plugin.presentation.PluginDashboardViewModel
import com.aharou.feature.plugin.presentation.PluginPanelState
import com.aharou.feature.plugin.presentation.currentLanguageTag
import com.aharou.feature.plugin.presentation.pluginPageIcon
import com.aharou.feature.settings.domain.model.AdaptiveCardAction
import com.aharou.feature.settings.domain.model.DashboardContext
import compose.icons.FeatherIcons
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.RefreshCw

@Composable
internal fun rememberPluginPanels(
    sessionId: String,
    isBusy: Boolean,
    context: (() -> DashboardContext)?
): List<PluginPanelState> {
    if (context == null || sessionId.isBlank()) return emptyList()
    val viewModel: PluginDashboardViewModel = hiltViewModel()
    val targets by viewModel.targets.collectAsStateWithLifecycle(initialValue = emptyList())
    if (targets.isEmpty()) return emptyList()
    val latestContext by rememberUpdatedState<() -> DashboardContext>(context)
    val panels = targets.map { target ->
        key(sessionId, target) {
            val scope = rememberCoroutineScope()
            val panel = remember { viewModel.panel(sessionId, target, scope) }
            if (target.dashboard != null) {
                // 首次渲染独立于 refreshOn：只订阅 button 的面板没有卡片就没有按钮可点。
                LaunchedEffect(panel) { panel.load(latestContext()) }
            }
            val android = LocalContext.current
            LaunchedEffect(panel.message, panel.failed) {
                val message = panel.message ?: if (panel.failed && target.dashboard == null) {
                    android.getString(R.string.plugin_runtime_failed)
                } else null
                if (!message.isNullOrBlank()) Toast.makeText(android, message, Toast.LENGTH_SHORT).show()
                panel.consumeMessage()
            }
            panel
        }
    }
    val latestPanels by rememberUpdatedState(panels)
    if (targets.any { it.dashboard?.refreshesOn("llm") == true }) {
        LaunchedEffect(sessionId) {
            viewModel.newCalls(sessionId).collect {
                val snapshot = latestContext()
                latestPanels.filter { it.target.dashboard != null }.forEach { it.refresh(snapshot, "llm") }
            }
        }
    }
    var previousBusy by remember(sessionId) { mutableStateOf(isBusy) }
    LaunchedEffect(sessionId, isBusy) {
        if (previousBusy && !isBusy) {
            val snapshot = latestContext()
            latestPanels.filter { it.target.dashboard != null }.forEach { it.refresh(snapshot, "done") }
        }
        previousBusy = isBusy
    }
    return panels
}

@Composable
internal fun PluginDashboardBars(
    panels: List<PluginPanelState>,
    context: (() -> DashboardContext)?,
    maxHeight: Dp,
    forceCollapse: Boolean,
    openUrl: (String) -> Unit
) {
    if (context == null) return
    val dashboards = panels.filter { it.target.dashboard != null }
    if (dashboards.isEmpty()) return
    val language = currentLanguageTag()
    var expanded by remember(dashboards) { mutableStateOf<PluginPanelState?>(null) }
    Column(
        Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        dashboards.forEach { panel ->
            key(panel) {
                val open = expanded === panel && !forceCollapse && !panel.card?.body.isNullOrEmpty()
                val manual = panel.target.dashboard?.refreshesOn("manual") == true
                Surface(shape = RoundedCornerShape(Radius.lg), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs)) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                if (panel.card == null && manual && !panel.busy) panel.refresh(context(), "manual")
                                else if (!panel.card?.body.isNullOrEmpty()) expanded = if (open) null else panel
                            },
                            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                panel.target.title.resolve(language),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!open && panel.card?.compact != null) {
                                Box(Modifier.weight(2f)) { PluginCard(panel, context, false, openUrl) }
                            }
                            if (panel.busy) {
                                CircularProgressIndicator(Modifier.size(Spacing.lg))
                            } else if (manual) {
                                IconButton(onClick = { panel.refresh(context(), "manual") }) {
                                    Icon(FeatherIcons.RefreshCw, stringResource(R.string.dashboard_tap_to_query), Modifier.size(Spacing.lg))
                                }
                            }
                            if (!panel.card?.body.isNullOrEmpty()) ExpandableChevronIcon(expanded = open)
                        }
                        if (panel.failed) Text(
                            stringResource(R.string.dashboard_query_failed),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (open) PluginCard(panel, context, true, openUrl)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PluginToolbarButtons(
    panels: List<PluginPanelState>,
    context: (() -> DashboardContext)?,
    enabled: Boolean,
    openUrl: (String) -> Unit
) {
    if (context == null) return
    val entries = panels.filter { it.target.dashboard == null }
    if (entries.isEmpty()) return
    val language = currentLanguageTag()
    var showMenu by remember(entries) { mutableStateOf(false) }
    var pending by remember(entries) { mutableStateOf<PluginPanelState?>(null) }
    fun open(panel: PluginPanelState) {
        showMenu = false
        if (panel.target.confirm) pending = panel else panel.refresh(context(), "manual")
    }
    val first = entries.first().target
    val available = enabled && entries.none { it.busy }
    Box {
        if (entries.any { it.busy }) {
            Box(Modifier.minimumInteractiveComponentSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(Spacing.lg))
            }
        } else if (entries.size == 1) {
            UploadIconButton(available, resolveIcon(first.icon) ?: pluginPageIcon(first.icon), first.title.resolve(language)) {
                open(entries.first())
            }
        } else {
            UploadIconButton(available, FeatherIcons.MoreHorizontal, stringResource(R.string.common_more)) { showMenu = true }
            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                entries.forEach { panel ->
                    DropdownMenuItem(
                        text = { Text(panel.target.title.resolve(language)) },
                        leadingIcon = { Icon(resolveIcon(panel.target.icon) ?: pluginPageIcon(panel.target.icon), null) },
                        enabled = available,
                        onClick = { open(panel) }
                    )
                }
            }
        }
    }
    pending?.let { panel ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(panel.target.title.resolve(language)) },
            text = { Text(stringResource(R.string.plugins_ext_entry_subtitle, panel.target.pluginId)) },
            confirmButton = {
                TextButton(enabled = available, onClick = { pending = null; panel.refresh(context(), "manual") }) {
                    Text(stringResource(R.string.common_ok))
                }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
    val active = entries.firstOrNull { it.card != null } ?: return
    key(active) {
        AdaptiveModalBottomSheet(onDismissRequest = active::dismiss, sheetGesturesEnabled = !active.busy) {
            Column(Modifier.fillMaxWidth().imePadding().padding(Spacing.lg).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(active.target.title.resolve(language), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (active.busy) CircularProgressIndicator(Modifier.size(Spacing.lg))
                }
                PluginCard(active, context, !active.card?.body.isNullOrEmpty(), openUrl)
            }
        }
    }
}

@Composable
private fun PluginCard(panel: PluginPanelState, context: () -> DashboardContext, expanded: Boolean, openUrl: (String) -> Unit) {
    val card = panel.card ?: return
    val android = LocalContext.current
    val submit: (String) -> Unit = { id -> panel.submit(context(), id) }
    DashboardInputsProvider(panel.inputs, panel::edit) {
        CompositionLocalProvider(LocalPanelSubmit provides submit, LocalPanelBusy provides panel.busy) {
            AdaptiveCardView(
                card = card,
                isExpanded = expanded,
                onRefresh = { _, _ -> panel.refresh(context(), "button") },
                onAction = { action ->
                    when (action) {
                        is AdaptiveCardAction.OpenUrl -> if (ExternalUrlPolicy.isSafeExternalUrl(action.url)) {
                            openUrl(action.url)
                        } else Toast.makeText(android, R.string.common_open_link_failed, Toast.LENGTH_SHORT).show()
                        is AdaptiveCardAction.CopyToClipboard -> {
                            val clipboard = android.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText(action.title, action.value))
                        }
                    }
                }
            )
        }
    }
}
