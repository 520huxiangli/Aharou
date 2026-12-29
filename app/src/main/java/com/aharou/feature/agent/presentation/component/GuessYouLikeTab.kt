package com.aharou.feature.agent.presentation.component

import android.text.format.DateUtils
import android.webkit.MimeTypeMap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.aharou.R
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.mcp.McpServerStatus
import com.aharou.feature.agent.domain.suggestion.Suggestion
import com.aharou.feature.agent.domain.suggestion.mutedBy
import com.aharou.feature.agent.presentation.AboutYouViewModel
import com.aharou.feature.connectors.presentation.ConnectorsSection
import com.aharou.feature.connectors.presentation.ConnectorsViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Image
import compose.icons.feathericons.RefreshCcw
import compose.icons.feathericons.ThumbsDown
import compose.icons.feathericons.ThumbsUp
import compose.icons.feathericons.X
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private const val FEED_PAGE_SIZE = 12

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuessYouLikeTab(
    sidebarVisible: Boolean,
    sessionId: String?,
    projectRoot: String?,
    onSend: (String) -> Unit,
    onConnectorDraft: (String) -> Unit,
    onOpenArtifact: (String) -> Unit,
    viewModel: AboutYouViewModel = hiltViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val care by viewModel.carePreferences.collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(sessionId, projectRoot, sidebarVisible) {
        if (sidebarVisible) viewModel.refresh(sessionId, projectRoot)
    }
    val matchesOwner = state.sessionId == sessionId && state.projectRoot == projectRoot
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val canReadSources = sidebarVisible && matchesOwner && state.ready && state.enabled && !sessionId.isNullOrBlank() && !projectRoot.isNullOrBlank()
    var sourcesOpen by remember(sessionId, projectRoot, canReadSources) { mutableStateOf(false) }
    if (canReadSources) {
        LaunchedEffect(lifecycle, sessionId, projectRoot) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.enterSources(sessionId.orEmpty(), projectRoot.orEmpty())
                try { awaitCancellation() } finally { viewModel.leaveSources() }
            }
        }
        if (sourcesOpen) care?.let { RecommendationSources(state, it, viewModel::saveSources) { sourcesOpen = false } }
    }
    val connectors: ConnectorsViewModel = hiltViewModel()
    val now by produceState(System.currentTimeMillis(), sidebarVisible) {
        while (sidebarVisible) {
            value = System.currentTimeMillis()
            delay(DateUtils.MINUTE_IN_MILLIS)
        }
    }
    val eligible = if (!matchesOwner || !state.enabled) emptyList() else {
        val entries by connectors.installed.collectAsStateWithLifecycle()
        val statuses by connectors.statuses.collectAsStateWithLifecycle()
        val available = !projectRoot.isNullOrBlank() && connectors.activeIn(projectRoot)
        // 只改变当前可见结果，不删历史，重连后保留原时间和反馈。
        remember(state.suggestions, entries, statuses, available, state.githubConnected, care, now) {
            val configured = entries.orEmpty().associateBy { it.server.name }
            val online = statuses.filter { it.state == McpServerStatus.State.CONNECTED && it.toolCount > 0 }
                .mapTo(mutableSetOf()) { it.name }
            state.suggestions.filter { card ->
                if (card.expiresAt != null && card.expiresAt <= now) return@filter false
                if (card.eventTime != null && card.eventTime <= now) return@filter false
                if (card.mutedBy(care?.muted.orEmpty())) return@filter false
                if (card.origin == "push" && (state.githubConnected != true || configured["github"]?.server?.enabled != true)) return@filter false
                val id = card.connectorId ?: return@filter true
                when (card.source) {
                    "连接器" -> entries != null && id !in configured
                    "已连接应用" -> available && configured[id]?.server?.enabled == true && id in online
                    else -> true
                }
            }
        }
    }
    var connectorQuery by remember(sessionId, projectRoot, state.enabled) { mutableStateOf<String?>(null) }
    var liked by rememberSaveable(sessionId, projectRoot) { mutableStateOf(false) }
    var newBatch by remember(sessionId, projectRoot, state.enabled) { mutableStateOf<Set<String>?>(null) }
    var restoring by remember(sessionId, projectRoot, state.enabled) { mutableStateOf(false) }
    val newIds = eligible.filter { it.isNew }.mapTo(linkedSetOf()) { it.id }
    val cards = when {
        liked -> eligible.filter { it.feedback == 1 }
        newBatch != null -> eligible.filter { newBatch?.contains(it.id) == true }
        else -> eligible
    }
    val hasCards = cards.isNotEmpty()

    val listState = key(sessionId, projectRoot, liked, newBatch) { rememberLazyListState() }
    var pageLimit by rememberSaveable(sessionId, projectRoot) { mutableIntStateOf(FEED_PAGE_SIZE) }
    val visibleCount = if (hasCards) minOf(pageLimit, cards.size) else 0
    val hasMore = hasCards && visibleCount < cards.size
    val pageEnd = if (hasMore) "suggestion:${cards[visibleCount - 1].id}" else null
    LaunchedEffect(listState, pageEnd) {
        if (pageEnd != null) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == pageEnd } }.first { it }
            pageLimit += FEED_PAGE_SIZE
        }
    }

    val onRefresh = { viewModel.refresh(sessionId, projectRoot, force = true) }
    var dismissTarget by remember(sessionId, projectRoot) { mutableStateOf<Suggestion?>(null) }
    val feedItems: LazyListScope.() -> Unit = feed@{
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.drawer_tab_guess_you_like),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (matchesOwner && state.enabled) {
                    IconButton(
                        onClick = onRefresh,
                        enabled = !state.loading,
                    ) {
                        Icon(FeatherIcons.RefreshCcw, stringResource(R.string.guess_you_like_refresh), Modifier.size(Spacing.lg))
                    }
                    IconButton(onClick = { viewModel.setEnabled(sessionId, projectRoot, false) }) {
                        Icon(FeatherIcons.X, stringResource(R.string.guess_disable), Modifier.size(Spacing.lg))
                    }
                } else if (matchesOwner) {
                    TextButton(onClick = { viewModel.setEnabled(sessionId, projectRoot, true) }) {
                        Text(stringResource(R.string.guess_enable))
                    }
                }
            }
        }

        if (!matchesOwner || (state.enabled && (state.loading || state.sourceLoading) && !hasCards)) {
            item(key = "loading") { FeedStatus(stringResource(R.string.guess_you_like_loading)) }
        }
        if (!matchesOwner || !state.enabled) return@feed

        if (!projectRoot.isNullOrBlank()) {
            item(key = "connectors") {
                Column(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { connectorQuery = "" }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.mcp_browse_directory))
                    }
                    if (state.githubConnected == false) {
                        TextButton(onClick = { connectorQuery = "github" }) {
                            Text(stringResource(R.string.guess_github_hint))
                        }
                    }
                }
            }
        }

        if (state.sourceErrors.isNotEmpty()) item(key = "source_errors") {
            TextButton(onClick = { viewModel.enterSources(sessionId.orEmpty(), projectRoot.orEmpty()) }) {
                Text(stringResource(R.string.skills_market_load_failed) + " · " + stringResource(R.string.guess_you_like_retry))
            }
        }
        val error = state.error
        if (!state.loading && error != null) {
            item(key = "error") {
                Column(modifier = Modifier.padding(Spacing.md)) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onRefresh) {
                        Text(stringResource(R.string.guess_you_like_retry))
                    }
                }
            }
        } else if (!state.loading && !state.sourceLoading && !hasCards) {
            item(key = "empty") { FeedStatus(stringResource(R.string.guess_you_like_empty)) }
        }

        items(visibleCount, key = { "suggestion:${cards[it].id}" }) { index ->
            val suggestion = cards[index]
            val plan = suggestion.plan
            val card = if (plan == null) suggestion else {
                val action = stringResource(R.string.guess_plan_continue)
                val steps = plan.steps.mapIndexed { i, step -> "${i + 1}. $step" }
                val evidence = stringResource(R.string.guess_plan_evidence, plan.evidence)
                val tradeoff = stringResource(R.string.guess_plan_tradeoff, plan.tradeoff)
                suggestion.copy(
                    body = (listOf(suggestion.body, evidence) + steps + tradeoff)
                        .filter { it.isNotBlank() }.joinToString("\n\n"),
                    button = action,
                    prompt = (listOf(action, suggestion.title) + steps).joinToString("\n")
                )
            }
            SuggestionCard(
                suggestion = card,
                now = now,
                projectRoot = projectRoot,
                canSend = matchesOwner && !state.sessionId.isNullOrBlank() && card.prompt.isNotBlank(),
                onSend = { onSend(card.prompt) },
                onConnector = { connectorQuery = it },
                onOpenArtifact = onOpenArtifact,
                onDismissRequest = { dismissTarget = suggestion },
                onFeedback = { value -> viewModel.feedback(suggestion.id, value) },
            )
        }
        if (!hasMore && state.memorySummary.isNotBlank()) {
            item(key = "memory_summary") {
                Column(modifier = Modifier.fillMaxWidth().padding(Spacing.md)) {
                    Text(
                        stringResource(R.string.guess_you_like_memory_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        state.memorySummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(top = Spacing.xs),
                    )
                }
            }
        }
    }
    val list: @Composable () -> Unit = {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            contentPadding = PaddingValues(bottom = Spacing.xl),
            content = feedItems,
        )
    }
    if (matchesOwner && state.enabled) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (canReadSources) TextButton(onClick = { sourcesOpen = true }) { Text(stringResource(R.string.skills_market_detail_source)) }
                FilterChip(selected = !liked && newBatch == null, onClick = { liked = false; newBatch = null },
                    label = { Text(stringResource(R.string.common_all)) })
                if (newIds.isNotEmpty() || newBatch != null) {
                    FilterChip(selected = newBatch != null, onClick = {
                        if (newIds.isEmpty()) newBatch = null else {
                            // 只确认用户主动打开的这一批，后台更新和抽屉预组成都不能清未读。
                            liked = false
                            newBatch = newIds
                            viewModel.acknowledge(newIds)
                        }
                    }, label = { Text("${stringResource(R.string.git_new)} · ${if (newIds.isEmpty()) cards.size else newIds.size}") })
                }
                FilterChip(selected = liked, onClick = { liked = !liked; newBatch = null },
                    label = { Text(stringResource(R.string.guess_feedback_up)) })
                if (state.hiddenTopics.isNotEmpty()) {
                    TextButton(onClick = { restoring = true }) { Text(stringResource(R.string.memory_archive_restore)) }
                }
            }
            PullToRefreshBox(isRefreshing = state.loading && hasCards, onRefresh = onRefresh, modifier = Modifier.fillMaxWidth().weight(1f)) { list() }
        }
        if (restoring && state.hiddenTopics.isNotEmpty()) {
            AlertDialog(onDismissRequest = { restoring = false }, title = { Text(stringResource(R.string.guess_dismiss_unwanted)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        state.hiddenTopics.forEach { topic ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(topic.substringAfter(':'), Modifier.weight(1f))
                                TextButton(onClick = {
                                    viewModel.restoreTopic(topic)
                                    if (state.hiddenTopics.size == 1) restoring = false
                                }) { Text(stringResource(R.string.memory_archive_restore)) }
                            }
                        }
                    }
                }, confirmButton = { TextButton(onClick = { restoring = false }) { Text(stringResource(R.string.common_close)) } })
        }
    } else {
        list()
    }
    connectorQuery?.takeIf { matchesOwner && state.enabled }?.let { query ->
        val close = {
            connectorQuery = null
            viewModel.onConnectorsClosed()
        }
        AdaptiveModalBottomSheet(
            onDismissRequest = close,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_connectors), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = close) { Icon(FeatherIcons.X, stringResource(R.string.common_close)) }
                }
                ConnectorsSection(
                    languageTag = LocalConfiguration.current.locales[0].toLanguageTag(),
                    viewModel = connectors,
                    initialQuery = query,
                    projectRoot = projectRoot,
                    onAddToInput = if (sessionId.isNullOrBlank()) null else { name ->
                        close()
                        onConnectorDraft(name)
                    },
                )
            }
        }
    }
    dismissTarget?.let { target ->
        DismissDialog(
            onDismiss = { dismissTarget = null },
            topic = target.topicKey.substringAfter(':'),
            onConfirm = { reasons, hideTopic ->
                viewModel.dismiss(target.id, reasons, hideTopic)
                dismissTarget = null
            },
        )
    }
}

@Composable
private fun FeedStatus(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(Spacing.md),
    )
}

@Composable
private fun SuggestionCard(
    suggestion: Suggestion,
    now: Long,
    projectRoot: String?,
    canSend: Boolean,
    onSend: () -> Unit,
    onConnector: (String) -> Unit,
    onOpenArtifact: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onFeedback: (Int) -> Unit,
) {
    Surface(
        color = MaterialTheme.semanticColors.cardSurface,
        shape = RoundedCornerShape(Radius.mdLarge),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (suggestion.source.isNotBlank()) {
                    Surface(
                        modifier = Modifier.weight(1f, fill = false),
                        shape = RoundedCornerShape(Radius.sm),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            if (suggestion.origin == "push") "GitHub · ${stringResource(R.string.git_push)}" else suggestion.source,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                        )
                    }
                }
                if (suggestion.createdAt > 0L) {
                    Text(
                        DateUtils.getRelativeTimeSpanString(suggestion.createdAt, now, DateUtils.MINUTE_IN_MILLIS).toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(suggestion.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
            suggestion.eventTime?.let { time ->
                Text(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(time)))
            }
            if (suggestion.body.isNotBlank()) {
                if (suggestion.origin != null) Text(suggestion.body) else MarkdownContent(
                    text = suggestion.body,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    compact = true,
                    cacheEnabled = false,
                )
            }
            suggestion.connectorId?.let { id ->
                OutlinedButton(onClick = { onConnector(id) }) {
                    Text(stringResource(R.string.mcp_browse_directory))
                }
            }
            suggestion.sourceUrl?.let { url ->
                if (suggestion.origin == null) ReleaseSourceLink(url) else {
                    val handler = LocalUriHandler.current
                    TextButton(onClick = { runCatching { handler.openUri(url) } }) {
                        Text(stringResource(R.string.tool_action_open_browser))
                    }
                }
            }
            suggestion.artifactPath?.takeIf { it.isNotBlank() }?.let { path ->
                val fileName = path.substringAfterLast('/')
                if (fileName.isNotBlank()) {
                    val extension = fileName.substringAfterLast('.', "").lowercase()
                    val isImage = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.startsWith("image/") == true
                    val imageFile by produceState<File?>(null, projectRoot, path) {
                        value = withContext(Dispatchers.IO) {
                            projectRoot?.let { resolveSuggestionArtifact(it, path) }
                        }
                    }
                    if (isImage && imageFile != null) {
                        AsyncImage(
                            model = imageFile,
                            contentDescription = fileName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)
                                .clip(RoundedCornerShape(Radius.sm)).clickable { onOpenArtifact(path) },
                        )
                    } else {
                        OutlinedButton(onClick = { onOpenArtifact(path) }, shape = RoundedCornerShape(Radius.sm)) {
                            Icon(if (isImage) FeatherIcons.Image else FeatherIcons.FileText, null, Modifier.size(Spacing.lg))
                            Text(fileName, modifier = Modifier.padding(start = Spacing.sm))
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (suggestion.prompt.isNotBlank()) TextButton(
                    onClick = onSend,
                    enabled = canSend,
                    modifier = Modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = Spacing.sm),
                ) {
                    Text(suggestion.button.ifBlank { stringResource(R.string.guess_you_like_action) })
                }
                FeedbackButton(suggestion.feedback == 1, FeatherIcons.ThumbsUp, stringResource(R.string.guess_feedback_up)) {
                    onFeedback(if (it) 1 else 0)
                }
                IconButton(onClick = onDismissRequest) {
                    Icon(FeatherIcons.ThumbsDown, stringResource(R.string.guess_feedback_down))
                }
            }
        }
    }
}

@Composable
private fun FeedbackButton(checked: Boolean, icon: ImageVector, label: String, onChange: (Boolean) -> Unit) {
    FilledTonalIconToggleButton(checked = checked, onCheckedChange = onChange) {
        Icon(icon, label, Modifier.size(Spacing.lg))
    }
}

@Composable
private fun DismissDialog(topic: String, onDismiss: () -> Unit, onConfirm: (List<String>, Boolean) -> Unit) {
    val labels = listOf(
        stringResource(R.string.guess_dismiss_irrelevant),
        stringResource(R.string.guess_dismiss_seen),
        stringResource(R.string.guess_dismiss_inaccurate),
        "${stringResource(R.string.guess_dismiss_unwanted)} · $topic",
    )
    val checked = remember { mutableStateListOf(false, false, false, false) }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.guess_feedback_down)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                labels.forEachIndexed { index, label ->
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        AppSwitch(checked = checked[index], onCheckedChange = { checked[index] = it })
                    }
                }
                AppTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = stringResource(R.string.guess_dismiss_note),
                    singleLine = false,
                    maxLines = 3,
                    colors = dialogTextFieldColors(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(labels.filterIndexed { index, _ -> checked[index] } + note.trim().orEmpty(), checked.last())
            }) { Text(stringResource(R.string.guess_dismiss_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
