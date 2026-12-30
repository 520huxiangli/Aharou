package com.aharou.feature.connectors.presentation

import android.graphics.Color as AndroidColor
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.feature.agent.domain.mcp.MCP_OAUTH_CUSTOM_SCHEME_REDIRECT
import com.aharou.feature.agent.domain.mcp.McpServerEntry
import com.aharou.feature.agent.domain.mcp.McpServerStatus
import com.aharou.feature.agent.domain.mcp.McpScope
import com.aharou.feature.agent.domain.mcp.McpToolDescriptor
import com.aharou.feature.connectors.domain.Connector
import com.aharou.feature.connectors.domain.ConnectorAuthKind
import com.aharou.feature.connectors.domain.ConnectorLibrary
import com.aharou.feature.settings.presentation.component.McpOAuthEntryPoint
import com.aharou.feature.settings.presentation.component.McpOAuthHost
import com.aharou.feature.settings.presentation.component.McpPill
import com.aharou.feature.settings.presentation.component.ModelSearchField
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.settings.presentation.component.SettingsGroup
import com.aharou.feature.settings.presentation.component.SettingsGroupHeader
import compose.icons.FeatherIcons
import compose.icons.feathericons.ExternalLink
import compose.icons.feathericons.Trash2
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 连接器目录页：按分类分组的远程 MCP 服务清单，支持关键词搜索；每行左侧是品牌色首字母圆标。
 * 点击未接入项按 [ConnectorAuthKind] 分流（OAuth 走既有授权面板，密钥类弹表单存凭据库），
 * 点击已接入项弹出启停/移除。授权面板复用设置页的 [McpOAuthHost]（其内已含 WebView 与错误映射）。
 */
@Composable
internal fun ConnectorsSection(
    languageTag: String?,
    viewModel: ConnectorsViewModel = hiltViewModel(),
    initialQuery: String = "",
    projectRoot: String? = null,
    onAddToInput: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val oauthController = remember(context) {
        EntryPointAccessors.fromApplication(context.applicationContext, McpOAuthEntryPoint::class.java)
            .mcpOAuthController()
    }
    val installed by viewModel.installed.collectAsStateWithLifecycle()
    val installedByConnector = remember(installed) { installed.orEmpty().associateBy { it.server.name } }
    val statuses by viewModel.statuses.collectAsStateWithLifecycle()
    val workspace by viewModel.workspace.collectAsStateWithLifecycle()
    val root = projectRoot ?: workspace?.path.orEmpty()
    val reconnecting by viewModel.reconnecting.collectAsStateWithLifecycle()
    val runtime = if (viewModel.activeIn(root)) statuses.associateBy { it.name } else emptyMap()
    val installError by viewModel.error.collectAsStateWithLifecycle()
    val deviceAuth by viewModel.deviceAuth.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    var filter by rememberSaveable { mutableStateOf(ConnectorFilter.ALL) }
    var keyTarget by remember { mutableStateOf<Connector?>(null) }
    var urlTarget by remember { mutableStateOf<Connector?>(null) }
    var clientTarget by remember { mutableStateOf<Connector?>(null) }
    var manageTarget by remember(root) { mutableStateOf<Connector?>(null) }
    var preview by remember(root) { mutableStateOf<Connector?>(null) }
    var deviceTarget by remember { mutableStateOf<Connector?>(null) }

    // 首次接入与「重新授权」共用同一套分流：按鉴权方式弹对应表单或直接写配置
    val startAuth: (Connector) -> Unit = { connector ->
        when (connector.authKind) {
            ConnectorAuthKind.NONE -> viewModel.installOpen(connector)
            ConnectorAuthKind.KEY_HEADER,
            ConnectorAuthKind.KEY_QUERY -> keyTarget = connector
            ConnectorAuthKind.URL -> urlTarget = connector
            ConnectorAuthKind.OAUTH_CLIENT_ID -> clientTarget = connector
            ConnectorAuthKind.DEVICE -> {
                deviceTarget = connector
                viewModel.beginDeviceAuth(connector)
            }
            else -> scope.launch {
                val prepared = viewModel.prepareOAuth(connector) ?: return@launch
                oauthController.open(prepared)
                oauthController.start("", "", MCP_OAUTH_CUSTOM_SCHEME_REDIRECT)
            }
        }
    }

    // 接入失败的提示看完就收走，否则会一直压在列表上方
    LaunchedEffect(installError) {
        if (installError != null) {
            delay(INSTALL_ERROR_NOTICE_MS)
            viewModel.consumeError()
        }
    }

    if (installed == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator()
        }
        return
    }
    val keyword = query.trim()
    val matches = remember(viewModel.catalog, keyword, initialQuery) {
        // 卡片按目录 ID 定位，避免简介里提到同一品牌的其他应用混入。
        if (initialQuery.isNotBlank() && keyword == initialQuery) {
            viewModel.catalog.filter { it.id == initialQuery }
        } else viewModel.catalog.filter { connector ->
            keyword.isEmpty() || listOf(connector.id, connector.name, connector.about.zh, connector.about.en)
                .any { it.contains(keyword, ignoreCase = true) }
        }
    }
    val grouped = matches.groupBy { connector ->
        connectorFilter(installedByConnector[connector.id]?.server?.enabled, runtime[connector.id]?.state)
    }
    val filtered = if (filter == ConnectorFilter.ALL) matches else grouped[filter].orEmpty()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = Spacing.lg)
        ) {
            Spacer(Modifier.height(Spacing.sm))
            ModelSearchField(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.connector_search_hint)
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                ConnectorFilter.entries.forEach { option ->
                    val count = if (option == ConnectorFilter.ALL) matches.size else grouped[option].orEmpty().size
                    if (count != 0 || option == filter || option == ConnectorFilter.ALL) {
                        FilterChip(
                            selected = option == filter,
                            onClick = { filter = option },
                            label = { Text("${stringResource(option.label)} · $count") },
                        )
                    }
                }
            }
            Spacer(Modifier.height(Spacing.sm))

            installError?.let { message ->
                Text(
                    text = stringResource(R.string.connector_install_failed, message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.connector_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = Spacing.xl)
                ) {
                    ConnectorLibrary.CATEGORY_ORDER.forEach { category ->
                        val rows = filtered.filter { it.category == category }
                        if (rows.isEmpty()) return@forEach
                        item(key = "category_$category") {
                            SettingsGroupHeader(text = stringResource(connectorCategoryLabel(category)))
                            SettingsGroup {
                                rows.forEachIndexed { index, connector ->
                                    if (index > 0) SettingsDivider()
                                    ConnectorRow(
                                        connector = connector,
                                        languageTag = languageTag,
                                        status = connectorFilter(installedByConnector[connector.id]?.server?.enabled, runtime[connector.id]?.state),
                                        onDetails = { preview = connector },
                                        onClick = {
                                            val entry = installedByConnector[connector.id]
                                            if (entry != null) manageTarget = connector else startAuth(connector)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        McpOAuthHost(oauthController)
    }

    keyTarget?.let { connector ->
        ConnectorKeyDialog(
            connector = connector,
            onDismiss = { keyTarget = null },
            onSubmit = { key ->
                viewModel.installWithKey(connector, key)
                keyTarget = null
            }
        )
    }
    urlTarget?.let { connector ->
        ConnectorUrlDialog(
            connector = connector,
            onDismiss = { urlTarget = null },
            onSubmit = { url ->
                viewModel.installWithUrl(connector, url)
                urlTarget = null
            }
        )
    }
    deviceTarget?.let { connector ->
        ConnectorDeviceDialog(
            connector = connector,
            state = deviceAuth,
            context = context,
            onDismiss = {
                viewModel.cancelDeviceAuth()
                deviceTarget = null
            }
        )
    }
    clientTarget?.let { connector ->
        ConnectorClientDialog(
            connector = connector,
            onDismiss = { clientTarget = null },
            onSubmit = { clientId, clientSecret ->
                clientTarget = null
                scope.launch {
                    val prepared = viewModel.prepareOAuth(connector) ?: return@launch
                    oauthController.open(prepared)
                    oauthController.start(clientId, clientSecret, MCP_OAUTH_CUSTOM_SCHEME_REDIRECT)
                }
            }
        )
    }
    preview?.let { connector ->
        val uri = LocalUriHandler.current
        val installedNow = connector.id in installedByConnector
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(connector.name) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    Text(connector.about.resolve(languageTag))
                    val auth = when (connector.authKind) {
                        ConnectorAuthKind.NONE -> stringResource(R.string.subagent_editor_none)
                        ConnectorAuthKind.DEVICE -> stringResource(R.string.connector_device_title, connector.name)
                        ConnectorAuthKind.KEY_HEADER, ConnectorAuthKind.KEY_QUERY -> stringResource(R.string.connector_key_field)
                        ConnectorAuthKind.OAUTH_CLIENT_ID -> stringResource(R.string.mcp_oauth_badge) + " · " + stringResource(R.string.connector_client_id)
                        ConnectorAuthKind.URL -> stringResource(R.string.connector_url_field)
                        ConnectorAuthKind.OAUTH, ConnectorAuthKind.AUTO -> stringResource(R.string.mcp_oauth_badge)
                    }
                    Text("${stringResource(R.string.mcp_auth_section)} · $auth")
                    connector.docs?.takeIf { it.isNotBlank() }?.let { url ->
                        TextButton(onClick = { runCatching { uri.openUri(url) } }) { Text(stringResource(R.string.connector_docs)) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    preview = null
                    if (installedNow) manageTarget = connector else startAuth(connector)
                }) { Text(stringResource(if (installedNow) R.string.extension_action_open else R.string.connector_key_submit)) }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text(stringResource(R.string.common_close)) } },
        )
    }
    manageTarget?.let { connector ->
        val entry = installedByConnector[connector.id] ?: return@let
        val status = runtime[connector.id]
        val state = connectorFilter(entry.server.enabled, status?.state)
        ConnectorManageDialog(
            connector = connector,
            entry = entry,
            state = state,
            tools = if (state == ConnectorFilter.CONNECTED) viewModel.tools(root, entry) else emptyList(),
            retrying = (root to connector.id) in reconnecting,
            onReconnect = if (viewModel.activeIn(root)) ({ viewModel.reconnect(root, connector.id) }) else null,
            onAddToInput = onAddToInput?.let { append ->
                { toolName ->
                    val current = viewModel.installed.value?.firstOrNull { it.server.name == connector.id }
                    val allowed = current?.let { viewModel.tools(root, it) }.orEmpty()
                    if (allowed.isNotEmpty() && (toolName == null || allowed.any { it.name == toolName })) {
                        append(if (toolName == null) connector.name else "${connector.name} · $toolName")
                    }
                }
            },
            error = installError,
            onToggle = { enabled -> viewModel.setEnabled(entry.server.name, enabled, entry.scope) },
            onRemove = {
                viewModel.remove(entry.server.name)
                manageTarget = null
            },
            // 密钥过期 / 授权失效时不必先移除再接：直接重走对应的接入流程，凭据会被覆盖
            onReauth = {
                manageTarget = null
                startAuth(connector)
            },
            onDismiss = { manageTarget = null }
        )
    }
}

internal enum class ConnectorFilter(@StringRes val label: Int) {
    ALL(R.string.common_all), CONNECTED(R.string.mcp_connected), FAILED(R.string.mcp_connection_failed),
    CONNECTING(R.string.mcp_connecting), DISABLED(R.string.connector_status_disabled),
    ENABLED(R.string.common_enabled), ABSENT(R.string.connector_status_off),
}

// 配置可能早于握手写入；禁用或移除时也不能被残留的连接状态覆盖。
internal fun connectorFilter(enabled: Boolean?, state: McpServerStatus.State?): ConnectorFilter = when {
    enabled == null -> ConnectorFilter.ABSENT
    !enabled -> ConnectorFilter.DISABLED
    state == McpServerStatus.State.CONNECTED -> ConnectorFilter.CONNECTED
    state == McpServerStatus.State.FAILED -> ConnectorFilter.FAILED
    state == McpServerStatus.State.CONNECTING -> ConnectorFilter.CONNECTING
    state == McpServerStatus.State.DISABLED -> ConnectorFilter.DISABLED
    else -> ConnectorFilter.ENABLED
}

/** 单条连接器行：品牌色首字母圆标 + 名称/简介 + 文档外链 + 接入状态。整行可点。 */
@Composable
private fun ConnectorRow(
    connector: Connector,
    languageTag: String?,
    status: ConnectorFilter,
    onDetails: () -> Unit,
    onClick: () -> Unit
) {
    val uriHandler = LocalUriHandler.current
    val brand = remember(connector.color) { parseBrandColor(connector.color) }
    val onBrand = if (brand.luminance() > 0.55f) Color.Black else Color.White

    val statusText = stringResource(status.label)
    val statusColor = when (status) {
        ConnectorFilter.CONNECTED -> MaterialTheme.colorScheme.tertiary
        ConnectorFilter.FAILED -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.lg, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(40.dp).clip(CircleShape).background(brand),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = connector.initial,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = onBrand
            )
        }

        Spacer(Modifier.width(Spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = connector.name,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = connector.about.resolve(languageTag),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(onClick = onDetails) { Text(stringResource(R.string.mcp_details)) }
        }

        val docs = connector.docs
        if (!docs.isNullOrBlank()) {
            IconButton(onClick = { runCatching { uriHandler.openUri(docs) } }) {
                Icon(FeatherIcons.ExternalLink, stringResource(R.string.connector_docs), Modifier.size(Spacing.lg))
            }
        }

        Spacer(Modifier.width(Spacing.sm))
        McpPill(
            text = statusText,
            textColor = statusColor,
            backgroundColor = statusColor.copy(alpha = 0.12f)
        )
    }
}

/** 密钥表单（header / query 形态）：密钥粘进来存凭据库，配置里只留占位符。 */
@Composable
private fun ConnectorKeyDialog(
    connector: Connector,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connector_key_title, connector.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                connector.auth.where?.takeIf { it.isNotBlank() }?.let { where ->
                    Text(
                        text = stringResource(R.string.connector_key_where, where),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = if (connector.authKind == ConnectorAuthKind.KEY_QUERY) {
                        stringResource(R.string.connector_key_query_hint, connector.auth.query ?: "key")
                    } else {
                        stringResource(R.string.connector_key_header_hint, connector.auth.header ?: "Authorization")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                AppTextField(
                    value = key,
                    onValueChange = { key = it; error = false },
                    label = stringResource(R.string.connector_key_field),
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    isError = error,
                    colors = dialogTextFieldColors()
                )
                if (error) {
                    Text(
                        text = stringResource(R.string.connector_key_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (key.isBlank()) error = true else onSubmit(key.trim()) }) {
                Text(stringResource(R.string.connector_key_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/**
 * 动态地址类（钉钉 MCP 广场等）：厂商给每人签发一个带 key 的完整 URL，目录里无法预置，
 * 安装时让用户粘贴整条地址，原样写进配置。
 */
@Composable
private fun ConnectorUrlDialog(
    connector: Connector,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connector_url_title, connector.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                connector.auth.where?.takeIf { it.isNotBlank() }?.let { where ->
                    Text(
                        text = stringResource(R.string.connector_url_where, where),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AppTextField(
                    value = url,
                    onValueChange = { url = it; error = false },
                    label = stringResource(R.string.connector_url_field),
                    singleLine = true,
                    isError = error,
                    colors = dialogTextFieldColors()
                )
                if (error) {
                    Text(
                        text = stringResource(R.string.connector_url_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = url.trim()
                if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                    onSubmit(trimmed)
                } else {
                    error = true
                }
            }) {
                Text(stringResource(R.string.connector_url_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** 自建 OAuth 应用表单：展示厂商开发者后台链接与需登记的回调地址，收 client id 后走授权。 */
@Composable
private fun ConnectorClientDialog(
    connector: Connector,
    onDismiss: () -> Unit,
    onSubmit: (String, String) -> Unit
) {
    val uriHandler = LocalUriHandler.current
    var clientId by remember { mutableStateOf("") }
    var clientSecret by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.imePadding(),
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.connector_client_title, connector.name),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.connector_client_intro),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                connector.auth.developer?.takeIf { it.isNotBlank() }?.let { developer ->
                    TextButton(onClick = { runCatching { uriHandler.openUri(developer) } }) {
                        Icon(FeatherIcons.ExternalLink, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(Spacing.xs))
                        Text(stringResource(R.string.connector_client_open_console))
                    }
                }
                Text(
                    text = stringResource(R.string.connector_client_redirect_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SelectionContainer {
                    Text(
                        text = MCP_OAUTH_CUSTOM_SCHEME_REDIRECT,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                AppTextField(
                    value = clientId,
                    onValueChange = { clientId = it; error = false },
                    label = stringResource(R.string.connector_client_id),
                    singleLine = true,
                    isError = error,
                    colors = dialogTextFieldColors()
                )
                AppTextField(
                    value = clientSecret,
                    onValueChange = { clientSecret = it },
                    label = stringResource(R.string.connector_client_secret),
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = dialogTextFieldColors()
                )
                if (error) {
                    Text(
                        text = stringResource(R.string.connector_client_id_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (clientId.isBlank()) error = true else onSubmit(clientId.trim(), clientSecret.trim())
            }) {
                Text(stringResource(R.string.connector_client_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** 已接入项的管理表单：启停开关 + 重新授权 / 重新填密钥 + 移除（移除二次确认）。 */
@Composable
private fun ConnectorManageDialog(
    connector: Connector,
    entry: McpServerEntry,
    state: ConnectorFilter,
    tools: List<McpToolDescriptor>,
    retrying: Boolean,
    onReconnect: (() -> Unit)?,
    onAddToInput: ((String?) -> Unit)?,
    error: String?,
    onToggle: (Boolean) -> Unit,
    onRemove: () -> Unit,
    onReauth: () -> Unit,
    onDismiss: () -> Unit
) {
    var confirming by remember(connector.id) { mutableStateOf(false) }
    var toolSearch by remember(connector.id) { mutableStateOf("") }
    var showTools by remember(connector.id) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(connector.name) },
        text = {
            if (confirming) {
                Text(stringResource(R.string.connector_remove_body))
            } else {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(if (entry.scope == McpScope.PROJECT) R.string.mcp_scope_project else R.string.mcp_scope_global))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.connector_enabled_label),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        AppSwitch(checked = entry.server.enabled, onCheckedChange = onToggle)
                    }
                    Text(stringResource(state.label), style = MaterialTheme.typography.labelLarge)
                    if (state == ConnectorFilter.CONNECTED) {
                        TextButton(onClick = { showTools = !showTools }, enabled = tools.isNotEmpty()) {
                            Text(stringResource(R.string.mcp_tools_count, tools.size))
                        }
                        if (showTools && tools.isNotEmpty()) {
                            ModelSearchField(query = toolSearch, onQueryChange = { toolSearch = it },
                                placeholder = stringResource(R.string.subagent_editor_tools_search))
                            val matches = tools.filter { it.name.contains(toolSearch.trim(), true) || it.description.orEmpty().contains(toolSearch.trim(), true) }
                            if (matches.isEmpty()) Text(stringResource(R.string.workflow_editor_no_tool_match))
                            matches.forEach { tool ->
                                SettingsDivider()
                                Text(tool.name, style = MaterialTheme.typography.titleSmall)
                                tool.description?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                if (onAddToInput != null) {
                                    TextButton(onClick = { onAddToInput(tool.name) }) { Text(stringResource(R.string.common_add_to_input)) }
                                }
                            }
                        }
                        if (!showTools && onAddToInput != null && tools.isNotEmpty()) {
                            TextButton(onClick = { onAddToInput(null) }) {
                                Text(stringResource(R.string.common_add_to_input))
                            }
                        }
                    }
                    if (onReconnect != null && entry.server.enabled && state != ConnectorFilter.CONNECTING) {
                        TextButton(onClick = onReconnect, enabled = !retrying) {
                            Text(stringResource(if (retrying) R.string.mcp_connecting else R.string.settings_reconnect))
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    // 密钥过期 / 授权失效时的唯一出路：不用先移除再重接，点这里直接重走一次接入流程
                    TextButton(onClick = onReauth) {
                        Text(stringResource(connectorReauthLabel(connector.authKind)))
                    }
                }
            }
        },
        confirmButton = {
            if (confirming) {
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.connector_remove), color = MaterialTheme.colorScheme.error)
                }
            } else {
                TextButton(onClick = { confirming = true }) {
                    Icon(FeatherIcons.Trash2, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(Spacing.xs))
                    Text(stringResource(R.string.connector_remove), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (confirming) confirming = false else onDismiss() }) {
                Text(stringResource(if (confirming) R.string.common_cancel else R.string.common_close))
            }
        }
    )
}

/** 管理弹层里那个按钮该叫什么：密钥类重填、OAuth 重新授权、免鉴权就直接重接。 */
@StringRes
private fun connectorReauthLabel(kind: ConnectorAuthKind): Int = when (kind) {
    ConnectorAuthKind.NONE -> R.string.connector_reauth_none
    ConnectorAuthKind.URL -> R.string.connector_reauth_url
    ConnectorAuthKind.KEY_HEADER,
    ConnectorAuthKind.KEY_QUERY -> R.string.connector_reauth_key
    ConnectorAuthKind.DEVICE -> R.string.connector_reauth_device
    else -> R.string.connector_reauth_oauth
}

/** 分类 id → 显示名。清单分类固定九种，未识别的一律归「其它」。 */
@StringRes
private fun connectorCategoryLabel(category: String): Int = when (category) {
    "work" -> R.string.connector_category_work
    "talk" -> R.string.connector_category_talk
    "files" -> R.string.connector_category_files
    "dev" -> R.string.connector_category_dev
    "data" -> R.string.connector_category_data
    "design" -> R.string.connector_category_design
    "money" -> R.string.connector_category_money
    "search" -> R.string.connector_category_search
    else -> R.string.connector_category_misc
}

/** 解析品牌色（#RRGGBB）；清单里个别颜色可能非法，退回中性灰避免整行渲染失败。 */

/**
 * 设备码登录面板：显示一串码 + 跳浏览器，其余交给轮询。
 *
 * 不在这里做轮询：面板会随列表滚动重建，轮询放 ViewModel 才不会被打断。
 */
@Composable
private fun ConnectorDeviceDialog(
    connector: Connector,
    state: ConnectorsViewModel.DeviceAuthUi,
    context: android.content.Context,
    onDismiss: () -> Unit
) {
    // 成功后自己关掉：此时配置已经写好、连接已重试，留着这个面板没有意义
    LaunchedEffect(state) {
        if (state is ConnectorsViewModel.DeviceAuthUi.Success) {
            delay(1_200L)
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connector_device_title, connector.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (state) {
                    ConnectorsViewModel.DeviceAuthUi.Idle -> Unit
                    is ConnectorsViewModel.DeviceAuthUi.Waiting -> {
                        if (state.userCode.isBlank()) {
                            Text(stringResource(R.string.connector_device_requesting))
                        } else {
                            Text(
                                text = stringResource(R.string.connector_device_step),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            SelectionContainer {
                                Text(
                                    text = state.userCode,
                                    style = MaterialTheme.typography.headlineMedium,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center
                                )
                            }
                            TextButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                android.net.Uri.parse(
                                                    state.verificationUri.ifBlank { "https://github.com/login/device" }
                                                )
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                }
                            ) { Text(stringResource(R.string.connector_device_open_browser)) }
                        }
                    }
                    is ConnectorsViewModel.DeviceAuthUi.Success ->
                        Text(stringResource(R.string.connector_device_success))
                    is ConnectorsViewModel.DeviceAuthUi.Failed -> Text(
                        text = stringResource(R.string.connector_device_failed, state.message),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

private fun parseBrandColor(hex: String): Color =
    runCatching { Color(AndroidColor.parseColor(hex)) }.getOrDefault(Color(0xFF8A8A8A))

/** 接入失败提示的存活时长：够看清一句话，又不至于一直压在列表上方。 */
private const val INSTALL_ERROR_NOTICE_MS = 6_000L
