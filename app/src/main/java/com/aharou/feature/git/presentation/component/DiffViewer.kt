package com.aharou.feature.git.presentation.component

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.core.util.LineDiff
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronUp
import compose.icons.feathericons.Edit3
import compose.icons.feathericons.File
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxThemes
import androidx.compose.ui.res.stringResource
import com.aharou.R
import kotlinx.coroutines.launch

/**
 * diff 视图所需的数据。由 [com.aharou.feature.git.presentation.GitViewModel] 在后台线程
 * 用 [LineDiff] 计算 + Highlights 着色后填充，UI 直接渲染。
 */
data class DiffData(
    val filePath: String,
    val oldRef: String,
    val newRef: String,
    val lines: List<DiffRow>,
    val addedCount: Int,
    val removedCount: Int,
    val isBinary: Boolean = false,
    val isLarge: Boolean = false
)

/**
 * 一行 diff 的完整渲染数据：类型 + 文本 + 高亮 + 旧/新行号。
 * 行号在 ViewModel 计算 diff 时一并算好，避免 LazyColumn 懒加载下 UI 层维护可变计数。
 */
data class DiffRow(
    val type: LineDiff.LineType,
    val text: String,
    val highlighted: AnnotatedString?,
    val oldLineNum: Int?,
    val newLineNum: Int?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiffViewerScreen(
    diffData: DiffData?,
    filePath: String?,
    onBack: () -> Unit,
    onOpenInEditor: ((String) -> Unit)? = null
) {
    BackHandler { onBack() }
    val path = diffData?.filePath ?: filePath
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    if (path == null) {
                        Text(
                            text = stringResource(R.string.git_computing_diff),
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else {
                        Column {
                            Text(
                                text = path.substringAfterLast('/'),
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = path,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    if (path != null && onOpenInEditor != null) {
                        IconButton(onClick = {
                            onBack()
                            onOpenInEditor(path)
                        }) {
                            Icon(
                                FeatherIcons.Edit3,
                                contentDescription = stringResource(R.string.git_open_in_editor),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        when {
            diffData == null -> DiffLoading(padding)
            diffData.isBinary -> BinaryHint(padding)
            diffData.isLarge -> LargeFileHint(diffData, padding)
            diffData.lines.isEmpty() -> EmptyDiff(padding)
            else -> DiffContent(diffData, padding)
        }
    }
}

@Composable
private fun DiffLoading(padding: androidx.compose.foundation.layout.PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(Spacing.sm))
            Text(stringResource(R.string.git_computing_diff), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** 变更块周围保留的未改动上下文行数。 */
private const val DIFF_CONTEXT_LINES = 3

/** Diff 展示列表项：实际代码行或折叠的未改动上下文占位行。 */
private sealed interface DiffDisplayItem {
    val key: String

    data class Line(val rawIndex: Int, val row: DiffRow) : DiffDisplayItem {
        override val key: String = "row-$rawIndex"
    }

    data class Collapsed(val startRawIndex: Int, val count: Int) : DiffDisplayItem {
        override val key: String = "fold-$startRawIndex"
    }
}

/**
 * 构建 Diff 展示列表和变更 hunk 起点索引列表：
 * - [foldContext] 为 true 时，将距任意变更行超过 [contextLines] 行的连续上下文折叠为占位行；
 *   若整文件无变更则保持原样不折叠。
 * - 返回 `(displayItems, hunkItemIndices)`，其中 `hunkItemIndices` 为每个连续变更块首行在 `displayItems` 中的索引。
 */
private fun buildDiffDisplay(
    lines: List<DiffRow>,
    foldContext: Boolean,
    expandedFolds: Set<Int>,
    contextLines: Int = DIFF_CONTEXT_LINES
): Pair<List<DiffDisplayItem>, List<Int>> {
    if (lines.isEmpty()) return emptyList<DiffDisplayItem>() to emptyList()
    val hasChanges = lines.any { it.type != LineDiff.LineType.CONTEXT }
    val items = ArrayList<DiffDisplayItem>(lines.size)

    if (!foldContext || !hasChanges) {
        lines.forEachIndexed { idx, row -> items.add(DiffDisplayItem.Line(idx, row)) }
    } else {
        val visible = BooleanArray(lines.size)
        for (i in lines.indices) {
            if (lines[i].type != LineDiff.LineType.CONTEXT) {
                val from = (i - contextLines).coerceAtLeast(0)
                val to = (i + contextLines).coerceAtMost(lines.lastIndex)
                for (k in from..to) visible[k] = true
            }
        }
        var i = 0
        while (i < lines.size) {
            if (visible[i]) {
                items.add(DiffDisplayItem.Line(i, lines[i]))
                i++
            } else {
                val start = i
                while (i < lines.size && !visible[i]) i++
                val count = i - start
                // 仅折叠 2 行及以上，避免「折叠 1 行」占一行反而浪费空间。
                if (count < 2 || start in expandedFolds) {
                    for (k in start until i) items.add(DiffDisplayItem.Line(k, lines[k]))
                } else {
                    items.add(DiffDisplayItem.Collapsed(start, count))
                }
            }
        }
    }

    val hunks = mutableListOf<Int>()
    var inChange = false
    items.forEachIndexed { idx, item ->
        val isChange = item is DiffDisplayItem.Line && item.row.type != LineDiff.LineType.CONTEXT
        if (isChange && !inChange) {
            hunks.add(idx)
            inChange = true
        } else if (!isChange) {
            inChange = false
        }
    }
    return items to hunks
}

@Composable
private fun DiffContent(diffData: DiffData, padding: androidx.compose.foundation.layout.PaddingValues) {
    val maxLineNum = diffData.lines.maxOfOrNull {
        maxOf(it.oldLineNum ?: 0, it.newLineNum ?: 0)
    } ?: 0
    val gutterWidth = remember(maxLineNum) {
        val chars = maxOf(3, maxLineNum.toString().length)
        (chars * 8 + 8).dp
    }
    var foldContext by remember(diffData) { mutableStateOf(true) }
    var expandedFolds by remember(diffData) { mutableStateOf(emptySet<Int>()) }
    val (displayItems, hunkIndices) = remember(diffData, foldContext, expandedFolds) {
        buildDiffDisplay(diffData.lines, foldContext, expandedFolds)
    }
    var currentHunk by remember(diffData, foldContext) { mutableIntStateOf(-1) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // 横向滚动只有一个实例（外层 Box），LazyColumn 宽度取最宽行的实测宽度，整列同步滚动。
    val hScroll = rememberScrollState()
    val textMeasurer = rememberTextMeasurer()
    val contentStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    val density = LocalDensity.current
    val contentWidth = remember(diffData, textMeasurer, density, gutterWidth) {
        val candidates = selectWidestCandidates(diffData.lines, limit = 8)
        val maxTextPx = candidates.maxOfOrNull { textMeasurer.measure(it.text, contentStyle).size.width } ?: 0
        with(density) { (maxTextPx + 24).toDp() } + gutterWidth * 2 + 1.dp + 14.dp + Spacing.lg
    }

    fun jumpToHunk(delta: Int) {
        if (hunkIndices.isEmpty()) return
        val next = when {
            currentHunk < 0 && delta > 0 -> 0
            currentHunk < 0 && delta < 0 -> hunkIndices.lastIndex
            else -> (currentHunk + delta + hunkIndices.size) % hunkIndices.size
        }
        currentHunk = next
        val targetIndex = (hunkIndices[next] - 1).coerceAtLeast(0)
        scope.launch { listState.animateScrollToItem(targetIndex) }
    }

    SelectionContainer {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            DiffStatsBar(
                added = diffData.addedCount,
                removed = diffData.removedCount,
                foldContext = foldContext,
                onToggleFold = {
                    foldContext = it
                    if (it) expandedFolds = emptySet()
                },
                hunkCount = hunkIndices.size,
                currentHunk = currentHunk,
                onPrevHunk = { jumpToHunk(-1) },
                onNextHunk = { jumpToHunk(1) }
            )
            HorizontalDivider(color = MaterialTheme.semanticColors.subtleBorder, thickness = 0.5.dp)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .horizontalScroll(hScroll)
            ) {
                LazyColumn(
                    modifier = Modifier
                        .width(maxOf(contentWidth, maxWidth))
                        .fillMaxHeight(),
                    state = listState
                ) {
                    itemsIndexed(displayItems, key = { _, item -> item.key }) { _, item ->
                        when (item) {
                            is DiffDisplayItem.Line -> DiffLineRow(item.row, gutterWidth)
                            is DiffDisplayItem.Collapsed -> CollapsedContextRow(
                                count = item.count,
                                onExpand = { expandedFolds = expandedFolds + item.startRawIndex }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffStatsBar(
    added: Int,
    removed: Int,
    foldContext: Boolean,
    onToggleFold: (Boolean) -> Unit,
    hunkCount: Int,
    currentHunk: Int,
    onPrevHunk: () -> Unit,
    onNextHunk: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "+$added",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.semanticColors.diffAdd,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = "-$removed",
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.semanticColors.diffRemove,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.weight(1f))
            if (hunkCount > 0) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (currentHunk >= 0) {
                        Text(
                            text = "${currentHunk + 1}/$hunkCount",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onPrevHunk, modifier = Modifier.size(28.dp)) {
                        Icon(
                            FeatherIcons.ChevronUp,
                            contentDescription = stringResource(R.string.diff_prev_hunk),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onNextHunk, modifier = Modifier.size(28.dp)) {
                        Icon(
                            FeatherIcons.ChevronDown,
                            contentDescription = stringResource(R.string.diff_next_hunk),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.width(Spacing.sm))
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable { onToggleFold(!foldContext) }
            ) {
                Text(
                    text = stringResource(R.string.diff_fold_context),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(Spacing.xs))
                AppSwitch(
                    checked = foldContext,
                    onCheckedChange = onToggleFold
                )
            }
        }
    }
}

@Composable
private fun CollapsedContextRow(
    count: Int,
    onExpand: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onExpand)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.diff_expand_hidden_lines, count),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun DiffLineRow(row: DiffRow, gutterWidth: androidx.compose.ui.unit.Dp) {
    val semantic = MaterialTheme.semanticColors
    val (bgColor, prefix, prefixColor) = when (row.type) {
        LineDiff.LineType.ADD -> Triple(semantic.diffAddBg, "+", semantic.diffAdd)
        LineDiff.LineType.REMOVE -> Triple(semantic.diffRemoveBg, "-", semantic.diffRemove)
        LineDiff.LineType.CONTEXT -> Triple(Color.Transparent, " ", MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val gutterBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    val gutterTextColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .background(bgColor),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = row.oldLineNum?.toString() ?: "",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = gutterTextColor,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            softWrap = false,
            modifier = Modifier
                .width(gutterWidth)
                .fillMaxHeight()
                .background(gutterBg)
                .padding(horizontal = Spacing.xs, vertical = 2.dp),
            maxLines = 1
        )
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        )
        Text(
            text = row.newLineNum?.toString() ?: "",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = gutterTextColor,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            softWrap = false,
            modifier = Modifier
                .width(gutterWidth)
                .fillMaxHeight()
                .background(gutterBg)
                .padding(horizontal = Spacing.xs, vertical = 2.dp),
            maxLines = 1
        )
        Text(
            text = prefix,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = prefixColor,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .padding(start = Spacing.xs, top = 2.dp)
                .width(14.dp)
        )
        if (row.highlighted != null) {
            Text(
                text = row.highlighted,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                softWrap = false,
                modifier = Modifier
                    .padding(end = Spacing.lg, top = 2.dp, bottom = 2.dp)
            )
        } else {
            Text(
                text = row.text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                softWrap = false,
                modifier = Modifier
                    .padding(end = Spacing.lg, top = 2.dp, bottom = 2.dp)
            )
        }
    }
}

@Composable
private fun EmptyDiff(padding: androidx.compose.foundation.layout.PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.diff_no_changes), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BinaryHint(padding: androidx.compose.foundation.layout.PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                FeatherIcons.File,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp)
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(stringResource(R.string.diff_binary_file), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LargeFileHint(diffData: DiffData, padding: androidx.compose.foundation.layout.PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                stringResource(R.string.diff_file_too_large),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                stringResource(R.string.diff_file_too_large_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 对一段文本做语法高亮，返回带 SpanStyle 的 AnnotatedString。
 * language 为 null 时返回 null（调用方降级为纯文本）。
 * darkMode 决定语法主题，须与当前 UI 主题一致，否则深色背景下 token 颜色不可见。
 */
fun highlightCode(code: String, language: SyntaxLanguage?, darkMode: Boolean): AnnotatedString? {
    if (language == null || code.isBlank()) return null
    return try {
        val highlights = Highlights.Builder()
            .code(code)
            .language(language)
            .theme(SyntaxThemes.default(darkMode = darkMode))
            .build()
        val codeHighlights = highlights.getHighlights()
        buildAnnotatedString {
            append(code)
            codeHighlights.forEach { h ->
                val style = when (h) {
                    is ColorHighlight -> SpanStyle(color = Color(h.rgb).copy(alpha = 1f))
                    is BoldHighlight -> SpanStyle(fontWeight = FontWeight.Bold)
                }
                addStyle(style, h.location.start, h.location.end)
            }
        }
    } catch (e: Exception) {
        null
    }
}

/**
 * 按文件扩展名推断语法语言。未识别返回 null（降级纯文本）。
 */
fun inferSyntaxLanguage(filePath: String): SyntaxLanguage? {
    val ext = filePath.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "kt", "kts" -> SyntaxLanguage.KOTLIN
        "java" -> SyntaxLanguage.JAVA
        "py" -> SyntaxLanguage.PYTHON
        "js", "mjs" -> SyntaxLanguage.JAVASCRIPT
        "ts" -> SyntaxLanguage.TYPESCRIPT
        "go" -> SyntaxLanguage.GO
        "rb" -> SyntaxLanguage.RUBY
        "php" -> SyntaxLanguage.PHP
        "swift" -> SyntaxLanguage.SWIFT
        "rs" -> SyntaxLanguage.RUST
        "c", "h", "cpp", "cc", "cxx", "hpp" -> SyntaxLanguage.CPP
        "cs" -> SyntaxLanguage.CSHARP
        "sh", "bash" -> SyntaxLanguage.SHELL
        "dart" -> SyntaxLanguage.DART
        "pl", "pm" -> SyntaxLanguage.PERL
        "coffee" -> SyntaxLanguage.COFFEESCRIPT
        else -> null
    }
}

/**
 * 先按等宽字体的估算视觉列数（ASCII 计 1、CJK/全角计 2、Tab 按 4 列制表位对齐）筛选最宽的前 [limit] 行，
 * 避免在组合期对全部 2000 行逐行同步调用昂贵的 `TextMeasurer.measure`。
 */
internal fun selectWidestCandidates(lines: List<DiffRow>, limit: Int = 8): List<DiffRow> {
    if (lines.size <= limit) return lines
    val topScores = IntArray(limit) { -1 }
    val topRows = arrayOfNulls<DiffRow>(limit)
    for (row in lines) {
        val score = estimateMonospaceColumns(row.text)
        if (score <= topScores[limit - 1]) continue
        var pos = limit - 1
        while (pos > 0 && score > topScores[pos - 1]) {
            topScores[pos] = topScores[pos - 1]
            topRows[pos] = topRows[pos - 1]
            pos--
        }
        topScores[pos] = score
        topRows[pos] = row
    }
    return topRows.filterNotNull()
}

internal fun estimateMonospaceColumns(text: String, tabSize: Int = 4): Int {
    var col = 0
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        i += Character.charCount(cp)
        when {
            cp == '\t'.code -> col += tabSize - (col % tabSize)
            cp < 0x20 || Character.getType(cp).let {
                it == Character.NON_SPACING_MARK.toInt() ||
                    it == Character.ENCLOSING_MARK.toInt() ||
                    it == Character.FORMAT.toInt()
            } -> Unit
            isWideCodePoint(cp) -> col += 2
            else -> col += 1
        }
    }
    return col
}

private fun isWideCodePoint(cp: Int): Boolean =
    cp in 0x1100..0x115F ||
        cp in 0x2E80..0x303E ||
        cp in 0x3040..0x33BF ||
        cp in 0x3400..0x4DBF ||
        cp in 0x4E00..0xA4CF ||
        cp in 0xAC00..0xD7A3 ||
        cp in 0xF900..0xFAFF ||
        cp in 0xFE10..0xFE6F ||
        cp in 0xFF01..0xFF60 ||
        cp in 0xFFE0..0xFFE6 ||
        cp in 0x1F300..0x1FAFF ||
        cp in 0x20000..0x3FFFD
