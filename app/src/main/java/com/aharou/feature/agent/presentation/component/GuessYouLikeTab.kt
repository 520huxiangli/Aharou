package com.aharou.feature.agent.presentation.component

import android.text.format.DateUtils
import android.webkit.MimeTypeMap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.aharou.R
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.dialogTextFieldColors
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.suggestion.Suggestion
import com.aharou.feature.agent.presentation.AboutYouViewModel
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
    sessionId: String?,
    projectRoot: String?,
    onSend: (String) -> Unit,
    onOpenArtifact: (String) -> Unit,
    viewModel: AboutYouViewModel = hiltViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    LaunchedEffect(sessionId, projectRoot) { viewModel.refresh(sessionId, projectRoot) }
    val matchesOwner = state.sessionId == sessionId && state.projectRoot == projectRoot
    val hasCards = matchesOwner && state.enabled && state.suggestions.isNotEmpty()
    val now by produceState(System.currentTimeMillis(), hasCards) {
        if (hasCards) {
            while (true) {
                value = System.currentTimeMillis()
                delay(DateUtils.MINUTE_IN_MILLIS)
            }
        }
    }

    val listState = key(sessionId, projectRoot) { rememberLazyListState() }
    var pageLimit by rememberSaveable(sessionId, projectRoot) { mutableIntStateOf(FEED_PAGE_SIZE) }
    val visibleCount = if (hasCards) minOf(pageLimit, state.suggestions.size) else 0
    val hasMore = hasCards && visibleCount < state.suggestions.size
    val pageEnd = if (hasMore) "suggestion:${state.suggestions[visibleCount - 1].id}" else null
    LaunchedEffect(listState, pageEnd) {
        if (pageEnd != null) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.key == pageEnd } }.first { it }
            pageLimit += FEED_PAGE_SIZE
        }
    }

    val onRefresh = { viewModel.refresh(sessionId, projectRoot, force = true) }
    var dismissTarget by remember { mutableStateOf<Suggestion?>(null) }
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

        if (!matchesOwner || (state.enabled && state.loading && !hasCards)) {
            item(key = "loading") { FeedStatus(stringResource(R.string.guess_you_like_loading)) }
        }
        if (!matchesOwner || !state.enabled) return@feed

        if (state.githubConnected == false && !state.loading) {
            item(key = "github_hint") {
                Text(
                    stringResource(R.string.guess_github_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.md),
                )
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
        } else if (!state.loading && !hasCards) {
            item(key = "empty") { FeedStatus(stringResource(R.string.guess_you_like_empty)) }
        }

        items(visibleCount, key = { "suggestion:${state.suggestions[it].id}" }) { index ->
            val suggestion = state.suggestions[index]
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
        PullToRefreshBox(isRefreshing = state.loading && hasCards, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) { list() }
    } else {
        list()
    }
    dismissTarget?.let { target ->
        DismissDialog(
            onDismiss = { dismissTarget = null },
            onConfirm = { reasons ->
                viewModel.dismiss(target.id, reasons)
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
                            suggestion.source,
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
            if (suggestion.body.isNotBlank()) {
                MarkdownContent(
                    text = suggestion.body,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    compact = true,
                    cacheEnabled = false,
                )
            }
            suggestion.sourceUrl?.let { url -> ReleaseSourceLink(url) }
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
                TextButton(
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
private fun DismissDialog(onDismiss: () -> Unit, onConfirm: (List<String>) -> Unit) {
    val labels = listOf(
        stringResource(R.string.guess_dismiss_irrelevant),
        stringResource(R.string.guess_dismiss_seen),
        stringResource(R.string.guess_dismiss_inaccurate),
        stringResource(R.string.guess_dismiss_unwanted),
    )
    val checked = remember { mutableStateListOf(false, false, false, false) }
    var note by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.guess_feedback_down)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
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
                onConfirm(labels.filterIndexed { index, _ -> checked[index] } + note.trim().takeIf { it.isNotBlank() }.orEmpty())
            }) { Text(stringResource(R.string.guess_dismiss_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
