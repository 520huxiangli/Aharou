package com.aharou.feature.agent.presentation.component

import android.content.ClipData
import android.content.ComponentCallbacks2
import com.aharou.core.util.MemoryTrimmer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.mikepenz.markdown.compose.LocalMarkdownColors
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.MarkdownSuccess
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeBackground
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.compose.elements.material.MarkdownBasicText
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State as MarkdownParseState
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxThemes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 代码块与行内代码共用字体。系统等宽（FontFamily.Monospace）缺下标字形且不回落，
// 内置 JetBrains Mono NL 经资源加载可走系统 fallback，能显示 ₀-₉ 等下标/上标字符。
internal val CodeFontFamily = FontFamily(Font(R.font.jetbrains_mono_nl))

internal class WeightedLruCache<K, V>(
    private val maxEntries: Int,
    private val maxWeight: Int,
    private val maxItemWeight: Int,
    private val itemWeight: (K, V) -> Int,
) {
    private val entries = LinkedHashMap<K, V>(maxEntries, 0.75f, true)
    private var weight = 0

    @Synchronized
    fun get(key: K): V? = entries[key]

    @Synchronized
    fun put(key: K, value: V) {
        val entryWeight = itemWeight(key, value)
        if (entryWeight > maxItemWeight || entryWeight > maxWeight) return
        entries.remove(key)?.let { weight -= itemWeight(key, it) }
        entries[key] = value
        weight += entryWeight
        while (entries.size > maxEntries || weight > maxWeight) {
            val eldest = entries.entries.iterator().next()
            weight -= itemWeight(eldest.key, eldest.value)
            entries.remove(eldest.key)
        }
    }

    @Synchronized
    fun findBest(predicate: (K, V) -> Int): V? {
        var bestMatch: V? = null
        var bestScore = 0
        for ((key, value) in entries) {
            val score = predicate(key, value)
            if (score > bestScore) {
                bestScore = score
                bestMatch = value
            }
        }
        return bestMatch
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
        weight = 0
    }

    @Synchronized
    fun trimHalf() {
        val targetCount = entries.size / 2
        val targetWeight = weight / 2
        val iter = entries.entries.iterator()
        while (iter.hasNext() && (entries.size > targetCount || weight > targetWeight)) {
            val eldest = iter.next()
            weight -= itemWeight(eldest.key, eldest.value)
            iter.remove()
        }
    }
}

internal const val MARKDOWN_CACHE_MAX_ENTRIES = 80
internal const val MARKDOWN_CACHE_MAX_WEIGHT = 1_000_000
internal const val MARKDOWN_CACHE_MAX_ITEM_WEIGHT = 100_000

/*
 * markdown 正文的渲染护栏阈值（与上游 OpenMinis 的 LARGE_MESSAGE_THRESHOLD_CHARS 同数量级）。
 *
 * 为什么是 32k：chat 里的长正文早就在 splitLongContent 里按 2k 拆过了，真正能落到这里
 * 的超长文本只有两类——文件预览的长 .md（几百 KB）和长任务把几十万字符的工具输出贴进正文。
 * 这类文本一旦整段进 mikepenz 解析器，AST 节点数、AnnotatedString、测量与组合内存会一起
 * 膨胀，结果就是主线程卡死或 OOM；而它的可读性本来也只能靠「展开后分段看」。32k 字符
 * ≈ 十几屏正文，远超人工阅读量，取在这个量级可以保证正常消息完全走原路径。
 */
internal const val MARKDOWN_GUARD_THRESHOLD_CHARS = 32_000

/**
 * 流式渲染窗口（字符）：流式气泡每 tick 重排且关掉了缓存与护栏，几十万字符的正文不截断就会
 * 在主线程全量预处理 + 整篇重解析。窗口取在护栏 [MARKDOWN_GUARD_THRESHOLD_CHARS] 之下，
 * 保证进解析器的流式文本永远够不到护栏；数值同时等于流式提示的阈值。
 *
 * 取 8k：流式期间每帧都在重解析，解析量要按「看得见多少」而不是「结束时能看多少」定——
 * 超出后根本不会进 Markdown 解析（见 [STREAMING_PLAIN_TAIL_CHARS] 与 StatusBubbles 的
 * StreamingBubble），收尾落库后仍由完整消息渲染。
 */
internal const val STREAMING_RENDER_WINDOW_CHARS = 8_000

/**
 * 超长流式正文只渲染末尾这么多字符，且**按纯文本**渲染：这段唯一的作用是「能看到模型正在写
 * 什么」，不做 Markdown 解析就不会每帧重建整篇 AST，主线程开销恒定。
 */
internal const val STREAMING_PLAIN_TAIL_CHARS = 3_000

/**
 * 取 [text] 末尾不超过 [maxChars] 的一段，起点对齐行首。
 *
 * 从行中间开切会把一行、甚至一个围栏代码块劈成两半；对齐行首只能避开劈行，劈在围栏中间
 * 仍会发生——流式期间只展示最近一段（顶端有提示），落库后的完整消息会正常渲染。
 */
internal fun streamingTailWindow(text: String, maxChars: Int = STREAMING_RENDER_WINDOW_CHARS): String {
    if (text.length <= maxChars) return text
    var start = text.length - maxChars
    val newline = text.indexOf('\n', start)
    if (newline in 0 until text.length - 1) start = newline + 1
    // 不把代理对（emoji 等）劈成半个字符
    while (start < text.length - 1 && text[start].isLowSurrogate()) start++
    return text.substring(start)
}

/** 占位里的纯文本预览长度：约两屏正文，足以认出这段是什么；不解析 markdown，成本恒定。 */
private const val MARKDOWN_GUARD_PREVIEW_CHARS = 4_000

/** 占位预览里单行的字符上限（同 ExpandableOutputText 的预览口径）。 */
private const val MARKDOWN_GUARD_PREVIEW_LINE_MAX_CHARS = 400

/** 展开态单段的上限与其行数上限：任一段交给 markdown 解析器都是有界的小块。 */
private const val MARKDOWN_GUARD_CHUNK_MAX_CHARS = 4_000
private const val MARKDOWN_GUARD_CHUNK_LINES = 40

/** 展开后首批 / 每批揭示的段数（一段约 1.2k~4k 字符）。 */
private const val MARKDOWN_GUARD_INITIAL_CHUNKS = 4
private const val MARKDOWN_GUARD_BATCH_CHUNKS = 4

/** 占位里「复制」的上限：再大就可能撑爆剪贴板的 Binder 事务（1MB 量级）。 */
private const val MARKDOWN_GUARD_COPY_MAX_CHARS = 200_000

internal class MarkdownRenderCache(
    maxEntries: Int = MARKDOWN_CACHE_MAX_ENTRIES
) {
    private val parsedStates = WeightedLruCache<String, MarkdownParseState.Success>(
        maxEntries = maxEntries,
        maxWeight = MARKDOWN_CACHE_MAX_WEIGHT,
        maxItemWeight = MARKDOWN_CACHE_MAX_ITEM_WEIGHT,
        itemWeight = { key, value -> key.length + value.content.length },
    )

    fun get(text: String): MarkdownParseState.Success? =
        parsedStates.get(text) ?: parsedStates.get(text.trim())

    fun getBestPrefix(text: String): MarkdownParseState.Success? {
        val exact = get(text)
        if (exact != null) return exact
        return parsedStates.findBest { key, _ ->
            if (key.length in 1..text.length && text.startsWith(key)) key.length else 0
        }
    }

    fun put(state: MarkdownParseState.Success) {
        if (state.content.length > MARKDOWN_CACHE_MAX_ITEM_WEIGHT / 2) return
        parsedStates.put(state.content, state)
        val trimmed = state.content.trim()
        if (trimmed != state.content) {
            parsedStates.put(trimmed, state)
        }
    }

    fun trim(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) parsedStates.clear()
        else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) parsedStates.trimHalf()
    }

    fun clear() = parsedStates.clear()
}

internal fun formatTokenCount(tokens: Long): String = when {
    tokens >= 1_000_000_000L -> "%.1fB".format(tokens / 1_000_000_000.0)
    tokens >= 1_000_000L -> "%.1fM".format(tokens / 1_000_000.0)
    tokens >= 1_000L -> "%.1fk".format(tokens / 1_000.0)
    else -> tokens.toString()
}

@Composable
internal fun MarkdownContent(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    cache: MarkdownRenderCache? = null,
    compact: Boolean = false,
    /** 解析未完成（Loading）时显示的内容；为 null 时回退显示原文纯文本（聊天流式场景）。 */
    loading: (@Composable () -> Unit)? = null,
    /** 长文本虚拟化渲染：正文改用 LazyColumn 逐块渲染（调用方需配合 heightIn 等有限高度约束
     *  才能触发懒加载），避免超大 md 一次性全量组合/测量造成的卡顿。 */
    lazyScroll: Boolean = false,
    cacheEnabled: Boolean = true,
    retainState: Boolean = true,
    /** 超长正文护栏：超过 [MARKDOWN_GUARD_THRESHOLD_CHARS] 时不解析 markdown，先给纯文本占位，
     *  点开后才分段解析渲染。正常长度完全走原路径。 */
    largeContentGuard: Boolean = true
) {
    // 流式/回放渲染（cacheEnabled = false 的那几处：聊天流式气泡、思考块 live 态）不进护栏：
    // 它们的文本每个 tick 都在变，护栏阈值一旦跨过就是「正文突然折叠成徽标」，
    // 而且每涨几个字符就会把展开状态重置一次；这些调用方自己已有有界策略（思考块的
    // lazyScroll + heightIn），保持它们原行为更安全。显式传 largeContentGuard = false 同样跳过。
    if (largeContentGuard && cacheEnabled && text.length > MARKDOWN_GUARD_THRESHOLD_CHARS) {
        var guardExpanded by rememberSaveable(text) { mutableStateOf(false) }
        if (guardExpanded) {
            RevealedMarkdownText(
                text = text,
                color = color,
                modifier = modifier,
                cache = cache,
                compact = compact,
                cacheEnabled = cacheEnabled,
                lazyScroll = lazyScroll,
            )
        } else {
            LargeMarkdownPlaceholder(
                text = text,
                color = color,
                modifier = modifier,
                onExpand = { guardExpanded = true },
            )
        }
        return
    }

    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val semantic = MaterialTheme.semanticColors

    // markdownColor / markdownTypography / markdownPadding / markdownDimens / markdownComponents
    // 都是库提供的 @Composable 工厂函数（内部自带 remember 记忆化），不能也无需再套一层
    // remember（套了会报 “@Composable invocations can only happen from ...”）。直接调用即可。
    val mdColors = markdownColor(
        text = color,
        codeBackground = semantic.mutedSurface,
        inlineCodeBackground = MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.22f else 0.12f),
        dividerColor = semantic.subtleBorder,
        tableBackground = semantic.mutedSurface,
    )

    val typography = MaterialTheme.typography
    // compact：正文、列表用 bodySmall，标题降一档，用于思考气泡等次要文本区域
    val body = if (compact) typography.bodySmall else typography.bodyMedium
    val bodyLineHeight = if (compact) 18.sp else 20.sp
    val codeSize = if (compact) 12.sp else 13.sp
    val mdTypography = markdownTypography(
        h1 = (if (compact) typography.titleMedium else typography.headlineSmall).copy(fontWeight = FontWeight.Bold, color = color),
        h2 = (if (compact) typography.titleSmall else typography.titleLarge).copy(fontWeight = FontWeight.Bold, color = color),
        h3 = (if (compact) typography.bodyLarge else typography.titleMedium).copy(fontWeight = FontWeight.SemiBold, color = color),
        h4 = (if (compact) typography.bodyMedium else typography.titleSmall).copy(fontWeight = FontWeight.SemiBold, color = color),
        h5 = (if (compact) typography.bodySmall else typography.bodyLarge).copy(fontWeight = FontWeight.Medium, color = color),
        h6 = (if (compact) typography.bodySmall else typography.bodyMedium).copy(fontWeight = FontWeight.Medium, color = color),
        paragraph = body.copy(color = color, lineHeight = bodyLineHeight),
        code = TextStyle(fontFamily = CodeFontFamily, fontSize = codeSize, color = MaterialTheme.colorScheme.onSurface),
        inlineCode = TextStyle(fontFamily = CodeFontFamily, color = MaterialTheme.colorScheme.onSurface),
        ordered = body.copy(color = color, lineHeight = bodyLineHeight),
        bullet = body.copy(color = color, lineHeight = bodyLineHeight),
        table = typography.bodySmall.copy(color = color),
    )

    val mdPadding = markdownPadding(
        block = 4.dp,
        list = 2.dp,
        listItemBottom = 1.dp,
        listIndent = 12.dp,
        codeBlock = PaddingValues(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    )

    val mdDimens = markdownDimens(
        codeBackgroundCornerSize = 6.dp,
        tableCellPadding = 6.dp,
        tableCornerSize = 6.dp,
    )

    val highlightsBuilder = remember(isDark) {
        Highlights.Builder().theme(SyntaxThemes.atom(darkMode = isDark))
    }

    val processed = remember(text, cacheEnabled) { MarkdownPreprocessor.process(text, cacheEnabled) }
    val baseTransformer = LocalMarkdownImageTransformer.current
    val mathTransformer = remember(baseTransformer, body.fontSize.value) {
        MathImageTransformer(baseTransformer, body.fontSize.value)
    }

    // 后台预热本条消息里的所有 LaTeX 公式：在 item 首次组合时就把 measure+render 摆到后台算好
    // 写缓存，等快速 fling 掠过时主线程 getOrMeasure 直接命中、不再同步 build drawable（实测单
    // 次高达 113ms，是 fling 抽搐的直接根因）。
    val density = LocalDensity.current
    val textSizePx = with(density) { body.fontSize.toPx() }
    val colorArgb = color.toArgb()
    LaunchedEffect(processed, textSizePx, colorArgb) {
        if (!processed.contains("aicode-math-")) return@LaunchedEffect
        withContext(Dispatchers.Default) {
            MathImageTransformer.prewarm(processed, textSizePx, colorArgb)
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.material3.LocalContentColor provides color
    ) {
        val mdState = androidx.compose.runtime.key(if (retainState) null else processed) {
            rememberMarkdownState(content = processed, retainState = retainState)
        }
        val parseState by mdState.state.collectAsState()
        // 委托属性不能智能转换，先取局部快照再判断
        val currentState = parseState
        val exactMatched = currentState is MarkdownParseState.Success && currentState.content == processed
        val cachedState = if (!exactMatched && cacheEnabled) cache?.get(processed) else null
        val parsedState: MarkdownParseState? = when {
            exactMatched -> currentState
            cachedState != null -> cachedState
            currentState is MarkdownParseState.Success -> null
            else -> currentState
        }

        // 只在需要前缀兜底（未命中精确解析且当前无已记住的成功态）时才查一次前缀，避免每次重组扫整表。
        var lastSuccessState by remember(cacheEnabled, retainState) {
            mutableStateOf<MarkdownParseState.Success?>(null)
        }
        if (parsedState is MarkdownParseState.Success) {
            if (retainState) lastSuccessState = parsedState
            if (cacheEnabled) cache?.put(parsedState)
        }

        val candidate: MarkdownParseState.Success? = when (parsedState) {
            is MarkdownParseState.Success -> parsedState
            is MarkdownParseState.Loading, null -> if (retainState) {
                lastSuccessState ?: if (cacheEnabled) cache?.getBestPrefix(processed) else null
            } else null
            is MarkdownParseState.Error -> null
        }

        // 选字时沿用上一帧实际显示的节点（包括纯文本占位），避免异步解析替换掉选区锚点。
        val selectionFocus = LocalMessageSelectionFocus.current
        val renderState = if (selectionFocus != null && cacheEnabled && !lazyScroll) {
            val held = remember(processed) { SelectionSnapshot(candidate) }
            val focused = selectionFocus()
            androidx.compose.runtime.SideEffect { if (!focused) held.displayed = candidate }
            if (focused) held.displayed else candidate
        } else candidate

        if (renderState != null) {
            // 长文本用 LazyColumn 逐块渲染时，animations（文本尺寸动画等）不适用，属预期。
            // 下面三个对象（successRenderer / mdComponents / mdAnimations）均 remember：不缓存的话
            // 每次重组都新建 lambda 实例，令下游 Markdown 无法 skip。
            val successRenderer: @Composable (
                state: MarkdownParseState.Success,
                components: MarkdownComponents,
                modifier: Modifier
            ) -> Unit = remember(lazyScroll) {
                if (lazyScroll) {
                    { state, components, m ->
                        // 不用库的 LazyMarkdownSuccess：它只按 startOffset 作 item key，内容原地变化时
                        // 同一位置会复用别的节点的内部渲染状态；这里补 key(node) 做节点级隔离。
                        LazyColumn(modifier = m) {
                            items(
                                items = state.node.children,
                                key = { node -> node.startOffset },
                                contentType = { node -> node.type }
                            ) { node ->
                                key(node) {
                                    MarkdownElement(node, components, state.content)
                                }
                            }
                        }
                    }
                } else {
                    { state, components, m ->
                        MarkdownSuccess(state = state, components = components, modifier = m)
                    }
                }
            }

            // markdownComponents 是 @Composable（内部自带记忆化），不能套 remember，直接调用。
            val mdComponents = markdownComponents(
                // 外层 SelectionContainer（MessageBubbles）统一负责选区；超长助手消息已由
                // AIChatPanel 拆成多条有界 item，不存在超长单 item 的选区树/交互失效问题。
                codeFence = {
                    // 流式期间（cacheEnabled = false）前序已闭合代码块内容不再增长，复用高亮缓存；
                    // 仅末尾还在生长的未闭合围栏跳过缓存，避免每帧往 LRU 里塞残缺前缀。
                    val useHighlightCache = cacheEnabled || it.node.endOffset < it.content.length
                    MarkdownCodeFence(
                        content = it.content,
                        node = it.node,
                    ) { code, language, style ->
                        ArtifactAwareCodeBlock(code, language, style, highlightsBuilder, showHeader = true, cacheEnabled = useHighlightCache)
                    }
                },
                codeBlock = {
                    val useHighlightCache = cacheEnabled || it.node.endOffset < it.content.length
                    MarkdownCodeBlock(
                        content = it.content,
                        node = it.node,
                    ) { code, language, style ->
                        ArtifactAwareCodeBlock(code, language, style, highlightsBuilder, showHeader = true, cacheEnabled = useHighlightCache)
                    }
                },
                // 库自带的表格按固定单元宽算总宽，列多时每列被压成竖排；改用带最小列宽的实现。
                table = {
                    FixedWidthMarkdownTable(
                        content = it.content,
                        node = it.node,
                        style = it.typography.table,
                    )
                },
            )

            Markdown(
                state = renderState,
                modifier = modifier,
                colors = mdColors,
                typography = mdTypography,
                padding = mdPadding,
                dimens = mdDimens,
                // 关闭段落文本的 animateContentSize：快速流式更新下它会持续追赶目标高度，反而弹性抖动。
                animations = markdownAnimations(animateTextSize = { this }),
                imageTransformer = mathTransformer,
                components = mdComponents,
                success = successRenderer,
            )
        } else if (loading != null) {
            loading()
        } else {
            PlainMarkdownText(
                text = text,
                color = color,
                modifier = modifier
            )
        }
    }
}

/**
 * 代码块高亮渲染：等价于库的 `MarkdownHighlightedCode`，但在把高亮区间写进 AnnotatedString
 * 之前先校验范围。highlights 引擎对部分内容会给出 start > end 的区间，库原实现直接调用
 * addStyle，AnnotatedString.Range 构造随即抛 "Reversed range is not supported"；该计算跑在
 * 库自己的后台协程里（produceState + Dispatchers.Default），异常直达线程默认处理器，
 * 调用方 try/catch 拦不住，表现为聊天页闪退。越界（end > code.length）同样会导致崩溃，
 * 一并丢弃。
 */
/**
 * 代码高亮结果的进程级缓存。高亮本身跑在 Dispatchers.Default（不卡主线程），但无跨视口
 * 缓存时 item 每次重进视口都会重跑高亮，完成后又触发一次主线程重组（从纯文本切到
 * 高亮文本）。fling 快速滚过大量代码块时这会挤满 Default 线程并制造密集重组。命中缓存
 * 时直接同步拿到结果作为 produceState 初值，既不重算也不闪纯文本。key 含 isDark（主题影响颜色）。
 */
private object CodeHighlightCache {
    private data class Key(val code: String, val language: String?, val dark: Boolean)

    private const val MAX = 128
    private val cache = object : LinkedHashMap<Key, AnnotatedString>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, AnnotatedString>?): Boolean = size > MAX
    }

    init {
        MemoryTrimmer.register { level ->
            if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                synchronized(cache) { cache.clear() }
            }
        }
    }

    fun get(code: String, language: String?, dark: Boolean): AnnotatedString? =
        synchronized(cache) { cache[Key(code, language, dark)] }

    fun put(code: String, language: String?, dark: Boolean, value: AnnotatedString) {
        synchronized(cache) { cache[Key(code, language, dark)] = value }
    }
}

/**
 * 代码块默认最大高度：超出后改在块内部细滚动（见 [SafeMarkdownHighlightedCode]）。
 */
private val CODE_BLOCK_MAX_HEIGHT = 400.dp

@Composable
internal fun SafeMarkdownHighlightedCode(
    code: String,
    language: String?,
    style: TextStyle,
    highlightsBuilder: Highlights.Builder,
    showHeader: Boolean,
    cacheEnabled: Boolean,
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val cached = if (cacheEnabled) CodeHighlightCache.get(code, language, isDark) else null
    val highlighted: AnnotatedString by produceState(
        initialValue = cached ?: AnnotatedString(code),
        code,
        language,
        isDark,
        cacheEnabled,
    ) {
        if (cached != null) return@produceState
        value = withContext(Dispatchers.Default) {
            buildHighlightedText(code, language, highlightsBuilder)
        }.also { if (cacheEnabled) CodeHighlightCache.put(code, language, isDark, it) }
    }

    MarkdownCodeBackground(
        color = LocalMarkdownColors.current.codeBackground,
        shape = RoundedCornerShape(LocalMarkdownDimens.current.codeBackgroundCornerSize),
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        showHeader = showHeader,
        language = language,
        code = code,
    ) {
        // 代码块限高内滚：长文件几百行时不再把整轮回复顶出屏幕；短代码块自然高度不受影响。
        // 横向滚动保留（长行仍可右滑），两个方向各自独立滚动。
        val verticalScrollState = rememberScrollState()
        MarkdownBasicText(
            text = highlighted,
            style = style,
            modifier = Modifier
                .heightIn(max = CODE_BLOCK_MAX_HEIGHT)
                .verticalScroll(verticalScrollState)
                .horizontalScroll(rememberScrollState())
                .padding(LocalMarkdownPadding.current.codeBlock),
        )
    }
}

internal fun buildHighlightedText(
    code: String,
    language: String?,
    highlightsBuilder: Highlights.Builder,
): AnnotatedString {
    // 高亮引擎本身也可能抛错（语言解析等），失败时退回纯文本，不让它影响消息渲染。
    val highlights = runCatching {
        val syntaxLanguage = language?.let { SyntaxLanguage.getByName(it) }
        highlightsBuilder.code(code)
            .let { if (syntaxLanguage != null) it.language(syntaxLanguage) else it }
            .build()
            .getHighlights()
    }.getOrDefault(emptyList())

    return buildAnnotatedString {
        append(code)
        for (highlight in highlights) {
            val start = highlight.location.start
            val end = highlight.location.end
            if (start < 0 || start >= end || end > code.length) continue
            val spanStyle = when (highlight) {
                is ColorHighlight -> SpanStyle(color = Color(highlight.rgb).copy(alpha = 1f))
                is BoldHighlight -> SpanStyle(fontWeight = FontWeight.Bold)
            }
            if (spanStyle != null) addStyle(spanStyle, start, end)
        }
    }
}

@Composable
private fun PlainMarkdownText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium.copy(color = color, lineHeight = 20.sp)
    )
}

/**
 * 超长 markdown 的轻量占位：一段纯文本预览 + 大小提示 + 复制/展开入口。全程不解析 markdown，
 * 所以不管正文多长，这里只有一次固定大小的 Text 测量。
 */
@Composable
private fun LargeMarkdownPlaceholder(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    onExpand: () -> Unit,
) {
    val semantic = MaterialTheme.semanticColors
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(text) { mutableStateOf(false) }
    val preview = remember(text) { markdownGuardPreview(text) }
    val shape = RoundedCornerShape(Radius.mdLarge)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(semantic.mutedSurface)
            .border(0.5.dp, semantic.subtleBorder, shape)
            .padding(horizontal = Spacing.md, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Text(
            text = breakableText(preview),
            style = MaterialTheme.typography.bodySmall,
            color = color.copy(alpha = 0.85f),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.computer_output_collapsed, formatOutputSize(text.length)),
                style = MaterialTheme.typography.labelSmall,
                color = semantic.subtleText,
            )
            Spacer(Modifier.weight(1f))
            if (text.length <= MARKDOWN_GUARD_COPY_MAX_CHARS) {
                Text(
                    text = stringResource(
                        if (copied) R.string.common_copy_success else R.string.common_copy
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable {
                            scope.launch {
                                copied = runCatching {
                                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("markdown", text)))
                                }.isSuccess
                            }
                        }
                        .padding(horizontal = Spacing.sm, vertical = 4.dp),
                )
            }
            Text(
                text = stringResource(R.string.common_expand),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { onExpand() }
                    .padding(horizontal = Spacing.sm, vertical = 4.dp),
            )
        }
    }
}

/**
 * 展开态：分段解析渲染。每段都是独立、有界的短 markdown（先按 markdown 结构切，再给仍超长的
 * 巨型代码块硬切），所以既不会出现「整段正文一次性进解析器」，也不会把全文拼回一个字符串。
 *
 * [lazyScroll] 为 true 时用 LazyColumn 逐段渲染（沿用调用方的有限高度约束，与正文主路径同一契约）：
 * 文件预览这类「整屏只有这一篇 markdown」的场景不需要逐批按钮，视口内组合即天然有界，
 * 而且保留原来「内容超屏可滚」的行为。反之用 Column + 「继续加载」，因为 chat 类调用方
 * 在 LazyColumn item 里，自己没有滚动容器。
 */
@Composable
private fun RevealedMarkdownText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    cache: MarkdownRenderCache?,
    compact: Boolean,
    cacheEnabled: Boolean,
    lazyScroll: Boolean,
) {
    val chunks = remember(text) { markdownGuardChunks(text) }
    val total = chunks.size

    if (lazyScroll) {
        LazyColumn(modifier = modifier) {
            items(count = total) { index ->
                key(index) {
                    MarkdownGuardChunk(
                        chunk = chunks[index],
                        color = color,
                        cache = cache,
                        compact = compact,
                        cacheEnabled = cacheEnabled,
                    )
                }
            }
        }
        return
    }

    var revealed by remember(text) {
        mutableStateOf(MARKDOWN_GUARD_INITIAL_CHUNKS.coerceAtMost(total))
    }
    Column(modifier = modifier.fillMaxWidth()) {
        for (index in 0 until revealed) {
            key(index) {
                MarkdownGuardChunk(
                    chunk = chunks[index],
                    color = color,
                    cache = cache,
                    compact = compact,
                    cacheEnabled = cacheEnabled,
                )
            }
        }
        if (revealed < total) {
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.computer_output_load_more, total - revealed),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { revealed = (revealed + MARKDOWN_GUARD_BATCH_CHUNKS).coerceAtMost(total) }
                    .padding(vertical = 4.dp),
            )
        }
    }
}

/** 展开态的一段：始终走无护栏的 MarkdownContent（段已是有界短文本，再拦就永远展不开）。 */
@Composable
private fun MarkdownGuardChunk(
    chunk: String,
    color: Color,
    cache: MarkdownRenderCache?,
    compact: Boolean,
    cacheEnabled: Boolean,
) {
    MarkdownContent(
        text = chunk,
        color = color,
        modifier = Modifier.fillMaxWidth(),
        cache = cache,
        compact = compact,
        cacheEnabled = cacheEnabled,
        // 分段已经是稳定短文本，不复用上一段解析结果，也避免每段各留一份状态。
        retainState = false,
        largeContentGuard = false,
    )
}

/** 占位预览：截取头部若干字符并给其中超长行封顶，不解析 markdown。 */
private fun markdownGuardPreview(text: String): String =
    capLineLengths(text.take(MARKDOWN_GUARD_PREVIEW_CHARS), MARKDOWN_GUARD_PREVIEW_LINE_MAX_CHARS) + "…"

/**
 * 展开态分段：先用 [splitLongContent] 按 markdown 结构切（代码围栏、表格、段落不拆散），
 * 再把仍超长的段（巨型代码块、无空行的超长单段）按字符/行数硬切，保证每段的解析与排版成本有界。
 */
private fun markdownGuardChunks(text: String): List<String> {
    val out = ArrayList<String>()
    for (chunk in splitLongContent(text)) {
        if (chunk.length <= MARKDOWN_GUARD_CHUNK_MAX_CHARS) {
            out.add(chunk)
        } else {
            for (range in boundedTextChunks(chunk, MARKDOWN_GUARD_CHUNK_MAX_CHARS, MARKDOWN_GUARD_CHUNK_LINES)) {
                out.add(chunk.substring(range.first, range.last + 1))
            }
        }
    }
    return out
}
