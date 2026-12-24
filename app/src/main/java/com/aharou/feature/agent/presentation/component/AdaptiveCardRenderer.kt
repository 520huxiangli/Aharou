package com.aharou.feature.agent.presentation.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.settings.domain.model.ActionButtonElement
import com.aharou.feature.settings.domain.model.AdaptiveCardAction
import com.aharou.feature.settings.domain.model.AdaptiveCardElement
import com.aharou.feature.settings.domain.model.AdaptiveCardRoot
import com.aharou.feature.settings.domain.model.BadgeElement
import com.aharou.feature.settings.domain.model.CardColor
import com.aharou.feature.settings.domain.model.CardPadding
import com.aharou.feature.settings.domain.model.ColumnElement
import com.aharou.feature.settings.domain.model.ColumnSetElement
import com.aharou.feature.settings.domain.model.ColumnWidth
import com.aharou.feature.settings.domain.model.ContainerElement
import com.aharou.feature.settings.domain.model.ContainerStyle
import com.aharou.feature.settings.domain.model.DividerElement
import com.aharou.feature.settings.domain.model.FactSetElement
import com.aharou.feature.settings.domain.model.FlowRowElement
import com.aharou.feature.settings.domain.model.ImageElement
import com.aharou.feature.settings.domain.model.InputNumberElement
import com.aharou.feature.settings.domain.model.InputTextElement
import com.aharou.feature.settings.domain.model.MetricElement
import com.aharou.feature.settings.domain.model.ProgressBarElement
import com.aharou.feature.settings.domain.model.RowElement
import com.aharou.feature.settings.domain.model.ScrollRowElement
import com.aharou.feature.settings.domain.model.SpacerElement
import com.aharou.feature.settings.domain.model.StatusDotElement
import com.aharou.feature.settings.domain.model.TabElement
import com.aharou.feature.settings.domain.model.TabSetElement
import com.aharou.feature.settings.domain.model.TextBlockElement
import com.aharou.feature.settings.domain.model.TextSize

/**
 * Adaptive Card 原生 Compose 渲染主入口。
 */
@Composable
fun AdaptiveCardView(
    card: AdaptiveCardRoot,
    isExpanded: Boolean,
    onAction: (AdaptiveCardAction) -> Unit = {},
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    if (!isExpanded) {
        // ── 收起态视图 ──
        if (card.compact != null) {
            RenderElement(card.compact, isCompact = true, onAction = onAction, onRefresh = onRefresh, modifier = modifier)
        } else {
            // 收起态：compact 优先，没有就取 body 前几个
            Row(
                modifier = modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.md)
            ) {
                card.body.take(3).forEach { element ->
                    Box(modifier = Modifier.weight(1f)) {
                        RenderElement(element, isCompact = true, onAction = onAction, onRefresh = onRefresh)
                    }
                }
            }
        }
    } else {
        // ── 展开态视图 ──
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            card.body.forEach { element ->
                RenderElement(element, isCompact = false, onAction = onAction, onRefresh = onRefresh)
            }
        }
    }
}

@Composable
internal fun RenderElement(
    element: AdaptiveCardElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    when (element) {
        is ColumnSetElement -> RenderColumnSet(element, isCompact, onAction, onRefresh, modifier)
        is ColumnElement -> RenderColumn(element, isCompact, onAction, onRefresh, modifier)
        is ContainerElement -> RenderContainer(element, isCompact, onAction, onRefresh, modifier)
        is RowElement -> RenderRow(element, isCompact, onAction, onRefresh, modifier)
        is FlowRowElement -> RenderFlowRow(element, isCompact, onAction, onRefresh, modifier)
        is ScrollRowElement -> RenderScrollRow(element, isCompact, onAction, onRefresh, modifier)
        is SpacerElement -> RenderSpacer(element, modifier)
        is ImageElement -> RenderImage(element, modifier)
        is TabSetElement -> RenderTabSet(element, isCompact, onAction, onRefresh, modifier)
        is TabElement -> {
            element.items.forEach { child ->
                RenderElement(child, isCompact, onAction, onRefresh)
            }
        }
        is ActionButtonElement -> RenderActionButton(element, onAction, onRefresh, modifier)
        is InputTextElement, is InputNumberElement -> RenderInputElement(element, modifier)
        is TextBlockElement -> RenderTextBlock(element, isCompact, modifier)
        is ProgressBarElement -> RenderProgressBar(element, isCompact, modifier)
        is MetricElement -> RenderMetric(element, isCompact, modifier)
        is BadgeElement -> RenderBadge(element, modifier)
        is StatusDotElement -> RenderStatusDot(element, modifier)
        is FactSetElement -> RenderFactSet(element, modifier)
        is DividerElement -> RenderDivider(element, modifier)
    }
}

@Composable
private fun RenderColumnSet(
    element: ColumnSetElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val spacingDp = element.gapDp?.dp ?: resolveSpacing(element.spacing)
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    val horizontalArrangement = when (element.horizontalAlignment?.trim()?.lowercase()) {
        "center" -> Arrangement.spacedBy(spacingDp, Alignment.CenterHorizontally)
        "right", "end" -> Arrangement.spacedBy(spacingDp, Alignment.End)
        else -> Arrangement.spacedBy(spacingDp, Alignment.Start)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .applyMargin(element.margin)
            .applyPadding(element.padding)
            .applyConstraints(minHeightDp = element.minHeightDp, maxHeightDp = element.maxHeightDp),
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = if (isCompact) Alignment.CenterVertically else Alignment.Top
    ) {
        element.columns.forEachIndexed { index, column ->
            if (!isCompact && index > 0 && column.separator) {
                // 列间竖直分割线
                Box(
                    modifier = Modifier
                        .padding(horizontal = Spacing.sm)
                        .width(1.dp)
                        .height(48.dp)
                        .background(borderColor)
                )
            }

            val colModifier = when (column.width) {
                is ColumnWidth.Auto -> Modifier.wrapContentWidth()
                is ColumnWidth.Stretch -> Modifier.weight(1f).fillMaxWidth()
                is ColumnWidth.Weighted -> Modifier.weight(column.width.weight)
                is ColumnWidth.Fixed -> Modifier.width(column.width.dp.dp)
            }
                .applyPadding(column.padding)
                .applyConstraints(
                    minWidthDp = column.minWidthDp,
                    maxWidthDp = column.maxWidthDp,
                    minHeightDp = column.minHeightDp,
                    maxHeightDp = column.maxHeightDp
                )

            Box(modifier = colModifier) {
                RenderColumn(column, isCompact, onAction, onRefresh)
            }
        }
    }
}

@Composable
private fun RenderColumn(
    column: ColumnElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val verticalArrangement = when (column.verticalContentAlignment?.trim()?.lowercase()) {
        "center" -> Arrangement.spacedBy(columnGap(column, isCompact), Alignment.CenterVertically)
        "bottom" -> Arrangement.spacedBy(columnGap(column, isCompact), Alignment.Bottom)
        else -> Arrangement.spacedBy(columnGap(column, isCompact), Alignment.Top)
    }
    val horizontalAlignment = when (column.horizontalAlignment?.trim()?.lowercase()) {
        "center" -> Alignment.CenterHorizontally
        "right", "end" -> Alignment.End
        else -> Alignment.Start
    }

    Column(
        modifier = modifier,
        verticalArrangement = verticalArrangement,
        horizontalAlignment = horizontalAlignment
    ) {
        column.items.forEach { child ->
            RenderElement(child, isCompact, onAction, onRefresh)
        }
    }
}

private fun columnGap(column: ColumnElement, isCompact: Boolean): Dp {
    return column.gapDp?.dp ?: resolveSpacing(column.spacing).let { if (it == 0.dp && isCompact) 3.dp else if (it == 0.dp) 4.dp else it }
}

@Composable
private fun RenderContainer(
    container: ContainerElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val (bgColor, borderCol) = resolveContainerColors(container.style)
    val topSpacing = resolveSpacing(container.spacing)
    val cornerRadius = container.cornerRadiusDp?.dp ?: Radius.sm
    val shape = RoundedCornerShape(cornerRadius)
    val innerGap = container.gapDp?.dp ?: Spacing.xs
    val defaultPadding = if (container.style == ContainerStyle.DEFAULT) {
        CardPadding.Zero
    } else {
        CardPadding(top = 4, right = 8, bottom = 4, left = 8)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = topSpacing)
            .applyMargin(container.margin)
            .applyConstraints(
                minWidthDp = container.minWidthDp,
                maxWidthDp = container.maxWidthDp,
                minHeightDp = container.minHeightDp,
                maxHeightDp = container.maxHeightDp
            )
            .clip(shape)
            .border(1.dp, borderCol, shape),
        shape = shape,
        color = bgColor
    ) {
        val effectivePadding = container.padding ?: defaultPadding
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .applyPadding(if (container.bleed) CardPadding.Zero else effectivePadding),
            verticalArrangement = Arrangement.spacedBy(innerGap)
        ) {
            container.items.forEach { child ->
                RenderElement(child, isCompact, onAction, onRefresh)
            }
        }
    }
}

@Composable
private fun RenderRow(
    row: RowElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val rowGap = row.gapDp?.dp ?: resolveSpacing(row.spacing)
    val verticalAlign = when (row.verticalAlignment?.trim()?.lowercase()) {
        "top" -> Alignment.Top
        "bottom" -> Alignment.Bottom
        else -> Alignment.CenterVertically
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .applyMargin(row.margin)
            .applyPadding(row.padding)
            .applyConstraints(minHeightDp = row.minHeightDp, maxHeightDp = row.maxHeightDp),
        horizontalArrangement = Arrangement.spacedBy(rowGap),
        verticalAlignment = verticalAlign
    ) {
        row.items.forEachIndexed { index, child ->
            val weight = row.itemWeights.getOrNull(index)
            val childModifier = when {
                weight != null -> Modifier.weight(weight)
                child is ColumnElement || child is ColumnSetElement -> Modifier.weight(1f)
                child is TextBlockElement && child.horizontalAlignment?.trim()?.lowercase() in setOf("right", "end") -> Modifier.weight(1f)
                else -> Modifier
            }
            Box(modifier = childModifier) {
                RenderElement(child, isCompact, onAction, onRefresh)
            }
        }
    }
}

@Composable
private fun RenderTextBlock(
    element: TextBlockElement,
    isCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val textColor = resolveColor(element.color, isSubtle = element.isSubtle)
    val fontSize = element.fontSizeSp?.sp
        ?: if (isCompact && element.size == TextSize.DEFAULT) 12.sp else resolveFontSize(element.size)
    val fontWeight = resolveFontWeight(element.weight)
    val lineHeight = element.lineHeightSp?.sp ?: TextUnit.Unspecified
    val textAlign = when (element.horizontalAlignment?.trim()?.lowercase()) {
        "center" -> TextAlign.Center
        "right", "end" -> TextAlign.End
        "justify" -> TextAlign.Justify
        else -> TextAlign.Start
    }
    val textModifier = if (element.horizontalAlignment != null) {
        modifier.fillMaxWidth()
    } else {
        modifier
    }
        .applyMargin(element.margin)
        .applyPadding(element.padding)

    Text(
        text = element.text,
        modifier = textModifier,
        fontSize = fontSize,
        lineHeight = lineHeight,
        fontWeight = fontWeight,
        color = textColor,
        textAlign = textAlign,
        maxLines = element.maxLines ?: if (isCompact) 1 else 3,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun RenderProgressBar(
    element: ProgressBarElement,
    isCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val activeColor = resolveColor(element.color, isSubtle = false)
    val trackBgColor = element.trackColor?.let { parseHexColor(it) }
        ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)

    val targetFraction = (element.value / 100f).coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = tween(if (element.animated) 300 else 0),
        label = "progressBarFraction"
    )

    val heightDp = if (isCompact) 4.dp else element.heightDp.dp
    val shape = if (element.cornerRadiusDp != null) {
        RoundedCornerShape(element.cornerRadiusDp.dp)
    } else {
        CircleShape
    }

    val displayText = when {
        !element.text.isNullOrBlank() -> element.text
        element.showPercent -> "${element.value.toInt()}%"
        else -> null
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .applyMargin(element.margin)
            .height(heightDp)
            .clip(shape)
            .background(trackBgColor),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction = animatedFraction)
                .fillMaxHeight()
                .clip(shape)
                .background(activeColor)
        )

        if (!displayText.isNullOrBlank() && !isCompact) {
            val textCol = element.textColor?.let { resolveColor(it, false) }
                ?: if (element.value > 50f) Color.White else MaterialTheme.colorScheme.onSurface
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = displayText,
                    fontSize = (element.heightDp * 0.7f).coerceIn(9f, 12f).sp,
                    fontWeight = FontWeight.Bold,
                    color = textCol,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun RenderMetric(
    element: MetricElement,
    isCompact: Boolean,
    modifier: Modifier = Modifier
) {
    val activeColor = resolveColor(element.color, isSubtle = false)

    if (isCompact) {
        // 收起态下的指标呈现
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (element.label.isNotBlank()) {
                    Text(
                        text = element.label,
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                val displayVal = if (element.value.isNotBlank()) element.value else "${element.percent?.toInt() ?: 0}%"
                Text(
                    text = displayVal,
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                    fontWeight = FontWeight.Bold,
                    color = activeColor
                )
            }
            if (element.percent != null) {
                RenderProgressBar(
                    ProgressBarElement(value = element.percent, color = element.color, heightDp = 4),
                    isCompact = true
                )
            }
        }
    } else {
        // 展开态下的卡片呈现
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (element.label.isNotBlank()) {
                Text(
                    text = element.label,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (element.percent != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val displayVal = if (element.value.isNotBlank()) element.value else "${element.percent.toInt()}%"
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = displayVal,
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                            fontWeight = FontWeight.Bold,
                            color = activeColor
                        )
                        RenderTrendBadge(element.trend)
                    }
                }
                RenderProgressBar(
                    ProgressBarElement(value = element.percent, color = element.color, heightDp = 6),
                    isCompact = false
                )
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = element.value,
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                        fontWeight = FontWeight.Bold,
                        color = if (element.color != CardColor.Default) activeColor else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (element.unit.isNotBlank()) {
                        Text(
                            text = element.unit,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    RenderTrendBadge(element.trend)
                }
            }

            if (element.subText.isNotBlank()) {
                Text(
                    text = element.subText,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun RenderTrendBadge(trend: String?) {
    if (trend.isNullOrBlank()) return
    when (trend.trim().lowercase()) {
        "up" -> Text(
            text = "▲",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.semanticColors.success
        )
        "down" -> Text(
            text = "▼",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun RenderBadge(
    element: BadgeElement,
    modifier: Modifier = Modifier
) {
    val (bgColor, borderColor) = resolveContainerColors(element.style)
    val textColor = when (element.style) {
        ContainerStyle.GOOD -> MaterialTheme.semanticColors.success
        ContainerStyle.WARNING -> MaterialTheme.semanticColors.warning
        ContainerStyle.ATTENTION -> MaterialTheme.colorScheme.error
        ContainerStyle.ACCENT -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(Radius.xs))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(Radius.xs))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            val iconVector = element.icon?.let { resolveIcon(it) }
            if (iconVector != null) {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    modifier = Modifier.size(11.dp),
                    tint = textColor
                )
            }
            Text(
                text = element.text,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                fontWeight = FontWeight.SemiBold,
                color = textColor
            )
        }
    }
}

@Composable
private fun RenderStatusDot(
    element: StatusDotElement,
    modifier: Modifier = Modifier
) {
    val dotColor = resolveColor(element.color, isSubtle = false)
    Box(
        modifier = modifier
            .size(element.sizeDp.dp)
            .clip(CircleShape)
            .background(dotColor)
    )
}

@Composable
private fun RenderFactSet(
    element: FactSetElement,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        element.facts.forEach { fact ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = fact.title,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = element.fontSizeSp?.sp ?: 12.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = fact.value,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = element.fontSizeSp?.sp ?: 12.sp),
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.End
                )
            }
        }
    }
}

@Composable
private fun RenderDivider(
    element: DividerElement,
    modifier: Modifier = Modifier
) {
    val spacing = resolveSpacing(element.spacing)
    Box(
        modifier = modifier
            .padding(vertical = spacing)
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    )
}

@Composable
private fun RenderSpacer(
    element: SpacerElement,
    modifier: Modifier = Modifier
) {
    val spacerModifier = when {
        element.heightDp != null -> modifier.height(element.heightDp.dp)
        element.widthDp != null -> modifier.width(element.widthDp.dp)
        else -> modifier.height(Spacing.sm)
    }
    Spacer(spacerModifier)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderFlowRow(
    element: FlowRowElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val hGap = element.gapDp?.dp ?: Spacing.sm
    val vGap = element.verticalGapDp?.dp ?: Spacing.xs

    FlowRow(
        modifier = modifier
            .fillMaxWidth()
            .applyMargin(element.margin)
            .applyPadding(element.padding)
            .applyConstraints(minHeightDp = element.minHeightDp, maxHeightDp = element.maxHeightDp),
        horizontalArrangement = Arrangement.spacedBy(hGap),
        verticalArrangement = Arrangement.spacedBy(vGap)
    ) {
        element.items.forEach { child ->
            RenderElement(child, isCompact, onAction, onRefresh)
        }
    }
}

@Composable
private fun RenderScrollRow(
    element: ScrollRowElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val gap = element.gapDp?.dp ?: Spacing.sm

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .applyMargin(element.margin)
            .applyPadding(element.padding)
            .applyConstraints(minHeightDp = element.minHeightDp, maxHeightDp = element.maxHeightDp),
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        element.items.forEach { child ->
            RenderElement(child, isCompact, onAction, onRefresh)
        }
    }
}

@Composable
private fun RenderImage(
    element: ImageElement,
    modifier: Modifier = Modifier
) {
    val iconVector = element.icon?.let { resolveIcon(it) } ?: return
    val tintColor = resolveColor(element.color, isSubtle = false)
    Icon(
        imageVector = iconVector,
        contentDescription = null,
        modifier = modifier
            .size(element.sizeDp.dp)
            .applyMargin(element.margin)
            .applyPadding(element.padding),
        tint = tintColor
    )
}

