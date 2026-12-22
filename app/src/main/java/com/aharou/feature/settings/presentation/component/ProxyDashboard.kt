package com.aharou.feature.settings.presentation.component

import android.app.Activity
import android.net.VpnService
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AharouButton
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.MinisOutlinedButton
import com.aharou.core.ui.MinisTextButton
import com.aharou.core.ui.SegmentedTabs
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.core.ui.rememberSafeDocumentPicker
import com.aharou.feature.proxy.ProxyGroup
import com.aharou.feature.proxy.NodeSort
import com.aharou.feature.proxy.ProxyPreferences
import com.aharou.feature.proxy.ProxyProfile
import com.aharou.feature.proxy.ProxyScope
import com.aharou.feature.proxy.RoutingMode
import com.aharou.feature.proxy.VpnPhase
import com.aharou.feature.proxy.VpnStatus
import com.aharou.feature.proxy.orderedChoices
import com.aharou.feature.settings.presentation.ProxyDashboardViewModel
import com.aharou.feature.settings.presentation.SettingsViewModel

@Composable
internal fun ProxyDashboard(
    settings: SettingsViewModel,
    model: ProxyDashboardViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val prefs by model.prefs.collectAsStateWithLifecycle()
    val status by model.status.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val message by model.message.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(0) }
    val running = status.phase == VpnPhase.CONNECTED || status.phase == VpnPhase.CONNECTING
    LaunchedEffect(message) {
        message?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            model.consumeMessage()
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) {
            model.connect()
        } else {
            Toast.makeText(context, R.string.proxy_dash_denied, Toast.LENGTH_LONG).show()
        }
    }
    Column(Modifier.fillMaxSize()) {
        SegmentedTabs(
            selected = tab,
            labels = listOf(stringResource(R.string.proxy_dash_builtin), stringResource(R.string.proxy_dash_manual)),
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
        )
        if (tab == 0) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            BuiltInProxy(model, prefs, status, busy, running) {
                try {
                    val intent = VpnService.prepare(context)
                    if (intent == null) model.connect() else permission.launch(intent)
                } catch (_: Exception) {
                    Toast.makeText(context, R.string.proxy_dash_permission_error, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            if (running) {
                Text(
                    stringResource(R.string.proxy_dash_paused),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                )
            }
            val config by settings.proxyConfig.collectAsStateWithLifecycle()
            val testState by settings.proxyTestState.collectAsStateWithLifecycle()
            ProxySection(
                config = config,
                testState = testState,
                onTestProxy = settings::testProxy,
                onSetEnabled = settings::setProxyEnabled,
                onSetType = settings::setProxyType,
                onSetHost = settings::setProxyHost,
                onSetPort = settings::setProxyPort,
                onSetUsername = settings::setProxyUsername,
                onSetPassword = settings::setProxyPassword,
                onSetNoProxy = settings::setProxyNoProxy
            )
        }
    }
}

@Composable
private fun BuiltInProxy(
    model: ProxyDashboardViewModel,
    prefs: ProxyPreferences,
    status: VpnStatus,
    busy: Boolean,
    running: Boolean,
    requestConnection: () -> Unit
) {
    var addSubscription by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val profile = prefs.active
    var groupName by remember(profile?.id) { mutableStateOf<String?>(null) }
    val live = status.takeIf { it.phase == VpnPhase.CONNECTED && it.profileId == profile?.id }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.xl)
    ) {
        item {
            SettingsGroup {
                SettingsRow(
                    title = phaseLabel(status),
                    subtitle = if (status.phase == VpnPhase.CONNECTED) {
                        val connected = prefs.profiles.firstOrNull { it.id == status.profileId }
                        stringResource(
                            R.string.proxy_dash_actual,
                            connected?.name ?: stringResource(R.string.proxy_dash_unknown),
                            scopeLabel(status.scope), modeLabel(status.mode)
                        )
                    } else null,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.proxy_dash_selected),
                    subtitle = profile?.name ?: stringResource(R.string.proxy_dash_empty)
                )
                Column(
                    modifier = Modifier.padding(horizontal = Spacing.lg).padding(bottom = Spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    Text(stringResource(R.string.proxy_dash_node_sort), style = MaterialTheme.typography.labelLarge)
                    SegmentedTabs(
                        selected = prefs.nodeSort.ordinal,
                        labels = NodeSort.entries.map { nodeSortLabel(it) },
                        onSelect = { model.setSort(NodeSort.entries[it]) },
                        enabled = !busy
                    )
                    Text(stringResource(R.string.proxy_dash_scope), style = MaterialTheme.typography.labelLarge)
                    SegmentedTabs(
                        selected = prefs.scope.ordinal,
                        labels = ProxyScope.entries.map { scopeLabel(it) },
                        onSelect = { model.setScope(ProxyScope.entries[it]) },
                        enabled = !busy
                    )
                    Text(stringResource(R.string.proxy_dash_mode), style = MaterialTheme.typography.labelLarge)
                    SegmentedTabs(
                        selected = prefs.mode.ordinal,
                        labels = RoutingMode.entries.map { modeLabel(it) },
                        onSelect = { model.setMode(RoutingMode.entries[it]) },
                        enabled = !busy
                    )
                    Hint(stringResource(when (prefs.mode) {
                        RoutingMode.RULE -> R.string.proxy_dash_rule_hint
                        RoutingMode.GLOBAL -> R.string.proxy_dash_global_hint
                        RoutingMode.DIRECT -> R.string.proxy_dash_direct_hint
                    }))
                    Hint(stringResource(R.string.proxy_dash_vpn_notice))
                    if (status.phase == VpnPhase.CONNECTED) {
                        if (status.waitingForNetwork) Hint(stringResource(R.string.proxy_dash_network_reconnecting))
                        status.route?.let { route ->
                            Hint(stringResource(R.string.proxy_dash_actual_route, route))
                        }
                        if (prefs.mode == RoutingMode.DIRECT) {
                            Hint(stringResource(R.string.proxy_dash_direct_warning))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                            MinisOutlinedButton(onClick = model::healthCheck, enabled = !busy) {
                                Text(stringResource(R.string.proxy_dash_health))
                            }
                            MinisOutlinedButton(
                                onClick = { profile?.let { model.testAll(it.id) } }, enabled = !busy
                            ) { Text(stringResource(R.string.proxy_dash_test_all)) }
                        }
                        status.health?.let { health ->
                            Hint(stringResource(R.string.proxy_dash_health_result, health.successful, health.responses.size, health.location ?: "-"))
                        }
                    }
                    AharouButton(
                        onClick = if (running) model::disconnect else requestConnection,
                        enabled = running || (profile != null && !busy),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(if (running) R.string.proxy_dash_disconnect else R.string.proxy_dash_connect))
                    }
                }
            }
        }
        item {
            SettingsGroupHeader(stringResource(R.string.proxy_dash_profiles))
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.proxy_dash_import),
                    onClick = { addSubscription = false }, enabled = !busy
                )
                SettingsDivider()
                SettingsRow(
                    title = stringResource(R.string.proxy_dash_subscribe),
                    onClick = { addSubscription = true }, enabled = !busy
                )
            }
        }
        items(prefs.profiles, key = { it.id }) { entry ->
            ProfileCard(entry, entry.id == prefs.activeId, busy, model)
        }
        if (profile != null) {
            item {
                SettingsGroupHeader(stringResource(R.string.proxy_dash_groups))
                Hint(stringResource(R.string.proxy_dash_groups_hint))
            }
            itemsIndexed(profile.groups, key = { _, group -> "group:${profile.id}:${group.name}" }) { i, group ->
                LazyGroupItem(i, profile.groups.size) {
                    SettingsRow(
                        title = groupLabel(group),
                        subtitle = groupSummary(group, profile, live),
                        onClick = { groupName = group.name }
                    )
                    if (i < profile.groups.lastIndex) SettingsDivider()
                }
            }
        }
    }
    addSubscription?.let { subscription ->
        AddProfileDialog(subscription, model, busy) { addSubscription = null }
    }
    if (profile != null) {
        profile.groups.firstOrNull { it.name == groupName }?.let { group ->
            GroupSheet(profile, group, live, prefs.nodeSort, busy, model) { groupName = null }
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun phaseLabel(status: VpnStatus) = stringResource(when (status.phase) {
    VpnPhase.OFF -> R.string.proxy_dash_off
    VpnPhase.NEEDS_PERMISSION -> R.string.proxy_dash_permission
    VpnPhase.CONNECTING -> R.string.proxy_dash_connecting
    VpnPhase.CONNECTED -> R.string.proxy_dash_connected
    VpnPhase.FAILED -> when (status.error) {
        "NEEDS_PERMISSION" -> R.string.proxy_dash_permission
        "NO_PROFILE" -> R.string.proxy_dash_empty
        "FOREGROUND_FAILED" -> R.string.proxy_dash_foreground_error
        "CORE_PREPARE_FAILED", "CORE_START_FAILED" -> R.string.proxy_dash_core_error
        "TUN_FAILED" -> R.string.proxy_dash_tun_error
        "SELECTION_FAILED" -> R.string.proxy_dash_selection_error
        "SERVICE_STOPPED" -> R.string.proxy_dash_stopped
        else -> R.string.proxy_dash_connect_error
    }
})

@Composable
private fun scopeLabel(scope: ProxyScope?) = stringResource(when (scope) {
    ProxyScope.APP -> R.string.proxy_dash_app
    ProxyScope.DEVICE -> R.string.proxy_dash_device
    null -> R.string.proxy_dash_unknown
})

@Composable
private fun modeLabel(mode: RoutingMode?) = stringResource(when (mode) {
    RoutingMode.RULE -> R.string.proxy_dash_rule
    RoutingMode.GLOBAL -> R.string.proxy_dash_global
    RoutingMode.DIRECT -> R.string.proxy_dash_direct
    null -> R.string.proxy_dash_unknown
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileCard(profile: ProxyProfile, active: Boolean, busy: Boolean, model: ProxyDashboardViewModel) {
    var deleting by remember { mutableStateOf(false) }
    var editInterval by remember { mutableStateOf(false) }
    SettingsGroup(Modifier.padding(top = Spacing.sm)) {
        SettingsRow(
            title = if (active) stringResource(R.string.proxy_dash_active, profile.name) else profile.name,
            subtitle = stringResource(
                R.string.proxy_dash_stats,
                stringResource(if (profile.subscription) R.string.proxy_dash_subscription else R.string.proxy_dash_local),
                profile.nodes.size, profile.ruleCount
            )
        )
        if (profile.subscription) {
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.proxy_dash_interval),
                subtitle = if (profile.intervalHours == 0) stringResource(R.string.proxy_dash_manual_update)
                    else stringResource(R.string.proxy_dash_hours, profile.intervalHours),
                enabled = !busy,
                onClick = { editInterval = true }
            )
        }
        FlowRow(Modifier.padding(horizontal = Spacing.sm), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            if (!active) {
                MinisTextButton(onClick = { model.activate(profile.id) }, enabled = !busy) {
                    Text(stringResource(R.string.proxy_dash_use))
                }
            }
            if (profile.subscription) {
                MinisTextButton(onClick = { model.refresh(profile.id) }, enabled = !busy) {
                    Text(stringResource(R.string.proxy_dash_refresh))
                }
            }
            MinisTextButton(onClick = { deleting = true }, enabled = !busy) {
                Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.proxy_dash_remove, profile.name)) },
            confirmButton = {
                MinisTextButton(onClick = { deleting = false; model.remove(profile.id) }, enabled = !busy) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { CancelAction { deleting = false } }
        )
    }
    if (editInterval) {
        var input by remember { mutableStateOf(profile.intervalHours.toString()) }
        val hours = input.toIntOrNull()
        AlertDialog(
            onDismissRequest = { editInterval = false },
            title = { Text(stringResource(R.string.proxy_dash_interval)) },
            text = {
                AppTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = stringResource(R.string.proxy_dash_hours_label),
                    supportingText = { Text(stringResource(R.string.proxy_dash_interval_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = hours == null || hours !in 0..8760,
                    colors = dialogTextFieldColors()
                )
            },
            confirmButton = {
                MinisTextButton(
                    onClick = { hours?.let { model.setInterval(profile.id, it) }; editInterval = false },
                    enabled = !busy && hours != null && hours in 0..8760
                ) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = { CancelAction { editInterval = false } }
        )
    }
}

@Composable
private fun CancelAction(cancel: () -> Unit) {
    MinisTextButton(onClick = cancel) { Text(stringResource(R.string.common_cancel)) }
}

@Composable
private fun AddProfileDialog(subscription: Boolean, model: ProxyDashboardViewModel, busy: Boolean, dismiss: () -> Unit) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val pick = rememberSafeDocumentPicker(
        mimeTypes = arrayOf("*/*"),
        onUnavailable = { Toast.makeText(context, R.string.document_picker_unavailable, Toast.LENGTH_LONG).show() }
    ) { uri ->
        model.importFile(name.trim(), uri)
        dismiss()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (subscription) R.string.proxy_dash_subscribe else R.string.proxy_dash_import)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = stringResource(R.string.proxy_dash_name),
                    isError = name.trim().length > 128,
                    colors = dialogTextFieldColors()
                )
                if (subscription) {
                    AppTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = stringResource(R.string.proxy_dash_url),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = dialogTextFieldColors()
                    )
                }
                Hint(stringResource(if (subscription) R.string.proxy_dash_url_hint else R.string.proxy_dash_file_hint))
            }
        },
        confirmButton = {
            MinisTextButton(
                onClick = {
                    if (subscription) {
                        model.subscribe(name.trim(), url.trim())
                        dismiss()
                    } else pick()
                },
                enabled = !busy && name.trim().length in 1..128 && (!subscription || url.isNotBlank())
            ) { Text(stringResource(if (subscription) R.string.common_add else R.string.proxy_dash_pick)) }
        },
        dismissButton = { CancelAction(dismiss) }
    )
}

@Composable
private fun groupLabel(group: ProxyGroup): String =
    if (group.name == "GLOBAL") stringResource(R.string.proxy_dash_global_node) else group.name

@Composable
private fun nodeSortLabel(sort: NodeSort) = stringResource(when (sort) {
    NodeSort.LATENCY -> R.string.proxy_dash_sort_latency
    NodeSort.SPEED -> R.string.proxy_dash_sort_speed
    NodeSort.STABILITY -> R.string.proxy_dash_sort_stability
    NodeSort.QUALITY -> R.string.proxy_dash_sort_quality
})

@Composable
private fun groupSummary(group: ProxyGroup, profile: ProxyProfile, live: VpnStatus?): String {
    val planned = when (group.type) {
        "select" -> profile.selections[group.name]?.let { stringResource(R.string.proxy_dash_choice, it) }
            ?: stringResource(R.string.proxy_dash_default, group.choices.firstOrNull().orEmpty())
        "fallback" -> stringResource(R.string.proxy_dash_fallback)
        else -> stringResource(R.string.proxy_dash_auto)
    }
    val actual = live?.selected?.get(group.name) ?: return planned
    return stringResource(R.string.proxy_dash_group_actual, planned, actual)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupSheet(
    profile: ProxyProfile,
    group: ProxyGroup,
    live: VpnStatus?,
    sort: NodeSort,
    busy: Boolean,
    model: ProxyDashboardViewModel,
    dismiss: () -> Unit
) {
    val testing by model.testing.collectAsStateWithLifecycle()
    val nodes = remember(profile.nodes) { profile.nodes.toHashSet() }
    val selectable = group.type == "select"
    val chosen = profile.selections[group.name]
    val actual = live?.selected?.get(group.name)
    AdaptiveModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(Modifier.fillMaxWidth().imePadding(), contentPadding = PaddingValues(bottom = Spacing.xl)) {
            item {
                SettingsRow(title = groupLabel(group), subtitle = groupSummary(group, profile, live))
                if (live == null) {
                    Text(
                        stringResource(R.string.proxy_dash_test_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
                    )
                }
            }
            items(orderedChoices(group, live, sort).distinct(), key = { it }) { choice ->
                SettingsDivider()
                SettingsRow(
                    title = choice,
                    subtitle = when {
                        choice == actual && choice == chosen -> stringResource(R.string.proxy_dash_choice_live)
                        choice == actual -> stringResource(R.string.proxy_dash_live)
                        choice == chosen -> stringResource(R.string.proxy_dash_selected)
                        else -> null
                    },
                    onClick = if (selectable && choice != chosen && !busy) {
                        { model.select(profile.id, group.name, choice) }
                    } else null,
                    trailing = {
                        if (choice in nodes && live != null) {
                            val delay = live.delays[choice]
                            MinisOutlinedButton(
                                onClick = { model.testDelay(profile.id, choice) },
                                enabled = testing == null && !busy
                            ) {
                                Text(when {
                                    choice == testing -> stringResource(R.string.proxy_dash_testing)
                                    delay != null && delay > 0 -> stringResource(R.string.proxy_dash_delay, delay)
                                    else -> stringResource(R.string.proxy_dash_test)
                                })
                            }
                        }
                    }
                )
            }
        }
    }
}
