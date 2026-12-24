package com.aharou.feature.agent.presentation.component

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.settings.domain.model.ActionButtonElement
import com.aharou.feature.settings.domain.model.AdaptiveCardAction
import com.aharou.feature.settings.domain.model.CardColor
import com.aharou.feature.settings.domain.model.CardPadding
import com.aharou.feature.settings.domain.model.ContainerStyle
import com.aharou.feature.settings.domain.model.SpacingSize
import com.aharou.feature.settings.domain.model.TabElement
import com.aharou.feature.settings.domain.model.TabSetElement
import com.aharou.feature.settings.domain.model.TextSize
import com.aharou.feature.settings.domain.model.TextWeight
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.BarChart2
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Database
import compose.icons.feathericons.ExternalLink
import compose.icons.feathericons.HelpCircle

@Composable
internal fun RenderTabSet(
    element: TabSetElement,
    isCompact: Boolean,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    if (element.tabs.isEmpty()) return

    if (isCompact) {
        // 收起态：只渲染第一个 tab 的内容
        element.tabs.first().items.forEach { child ->
            RenderElement(child, isCompact, onAction, onRefresh)
        }
        return
    }

    var selectedTabIndex by rememberSaveable { mutableStateOf(0) }
    val safeIndex = selectedTabIndex.coerceIn(0, element.tabs.lastIndex)
    val isPills = element.tabStyle?.trim()?.lowercase() == "pills"
    val isBottom = element.tabPosition?.trim()?.lowercase() == "bottom"

    Column(
        modifier = modifier
            .fillMaxWidth()
            .applyMargin(element.margin)
            .applyPadding(element.padding)
    ) {
        val tabBar: @Composable () -> Unit = {
            if (isPills) {
                RenderPillsTabBar(
                    tabs = element.tabs,
                    selectedIndex = safeIndex,
                    onSelect = { selectedTabIndex = it },
                    indicatorColor = element.indicatorColor,
                    backgroundColor = element.tabBackgroundColor,
                    contentColor = element.tabContentColor,
                    cornerRadiusDp = element.cornerRadiusDp
                )
            } else {
                PrimaryScrollableTabRow(
                    selectedTabIndex = safeIndex,
                    edgePadding = 0.dp,
                    containerColor = element.tabBackgroundColor?.let { resolveColor(it, false) } ?: Color.Transparent,
                    contentColor = element.tabContentColor?.let { resolveColor(it, false) } ?: MaterialTheme.colorScheme.primary,
                    divider = {}
                ) {
                    element.tabs.forEachIndexed { index, tab ->
                        Tab(
                            selected = safeIndex == index,
                            onClick = { selectedTabIndex = index },
                            text = {
                                TabLabel(
                                    tab = tab,
                                    selected = safeIndex == index,
                                    indicatorColor = element.indicatorColor,
                                    contentColor = element.tabContentColor
                                )
                            }
                        )
                    }
                }
            }
        }

        if (!isBottom) {
            tabBar()
        }

        AnimatedContent(
            targetState = safeIndex,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(150)) },
            label = "tabContent"
        ) { tabIndex ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                element.tabs.getOrNull(tabIndex)?.items?.forEach { child ->
                    RenderElement(child, isCompact = false, onAction = onAction, onRefresh = onRefresh)
                }
            }
        }

        if (isBottom) {
            tabBar()
        }
    }
}

@Composable
private fun TabLabel(
    tab: TabElement,
    selected: Boolean,
    indicatorColor: CardColor?,
    contentColor: CardColor?
) {
    val activeColor = if (selected) {
        tab.color?.let { resolveColor(it, false) }
            ?: indicatorColor?.let { resolveColor(it, false) }
            ?: MaterialTheme.colorScheme.primary
    } else {
        contentColor?.let { resolveColor(it, false) }
            ?: MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val iconVector = tab.icon?.let { resolveIcon(it) }
        if (iconVector != null) {
            Icon(
                imageVector = iconVector,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = activeColor
            )
        }
        Text(
            text = tab.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = activeColor
        )
        if (!tab.badge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (selected) activeColor else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    .padding(horizontal = 4.dp, vertical = 1.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = tab.badge,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = MaterialTheme.colorScheme.surface,
                    maxLines = 1
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RenderPillsTabBar(
    tabs: List<TabElement>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    indicatorColor: CardColor?,
    backgroundColor: CardColor?,
    contentColor: CardColor?,
    cornerRadiusDp: Int?
) {
    val pillRadius = cornerRadiusDp?.dp ?: Radius.sm
    val selectedBg = indicatorColor?.let { resolveColor(it, false) }
        ?: MaterialTheme.colorScheme.primaryContainer
    val selectedFg = indicatorColor?.let { resolveColor(it, false) }
        ?: MaterialTheme.colorScheme.primary
    val unselectedFg = contentColor?.let { resolveColor(it, false) }
        ?: MaterialTheme.colorScheme.onSurfaceVariant

    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                backgroundColor?.let { resolveColor(it, false) } ?: Color.Transparent
            )
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        tabs.forEachIndexed { index, tab ->
            val selected = selectedIndex == index
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(pillRadius))
                    .clickable { onSelect(index) },
                shape = RoundedCornerShape(pillRadius),
                color = if (selected) selectedBg else Color.Transparent
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val iconVector = tab.icon?.let { resolveIcon(it) }
                    if (iconVector != null) {
                        Icon(
                            imageVector = iconVector,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = if (selected) selectedFg else unselectedFg
                        )
                    }
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) selectedFg else unselectedFg
                    )
                    if (!tab.badge.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (selected) selectedFg else unselectedFg)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tab.badge,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                color = MaterialTheme.colorScheme.surface,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

internal val LocalPanelSubmit = staticCompositionLocalOf<((String) -> Unit)?> { null }
internal val LocalPanelBusy = staticCompositionLocalOf { false }

@Composable
internal fun RenderActionButton(
    element: ActionButtonElement,
    onAction: (AdaptiveCardAction) -> Unit,
    onRefresh: (String, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val (bgColor, _) = resolveContainerColors(element.style)
    val submit = LocalPanelSubmit.current
    val disabled = element.disabled || LocalPanelBusy.current
    val fgColor = if (disabled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f) else resolveColor(element.color, false)
    val effectiveBg = if (disabled) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f) else if (element.style == ContainerStyle.DEFAULT) fgColor.copy(alpha = 0.12f) else bgColor
    val isRefresh = element.actionType.lowercase().let { it == "refresh" || it == "submit" }

    val action: AdaptiveCardAction? = when (element.actionType.lowercase()) {
        "refresh" -> null
        "copy", "copytoclipboard" -> element.value?.takeIf { it.isNotBlank() }
            ?.let { AdaptiveCardAction.CopyToClipboard(element.title, it) }
        else -> element.url?.takeIf { it.isNotBlank() }
            ?.let { AdaptiveCardAction.OpenUrl(element.title, it, element.icon) }
    }
    if (!isRefresh && action == null && !element.disabled) return // 禁用的占位按钮常没有 url

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(Radius.sm))
            .applyMargin(element.margin)
            .applyPadding(element.padding)
            .clickable(enabled = !disabled) {
                when {
                    submit != null && element.actionType.equals("submit", ignoreCase = true) ->
                        submit(element.id ?: element.value ?: element.title)
                    isRefresh -> onRefresh(element.title, element.value)
                    else -> action?.let(onAction)
                }
            },
        shape = RoundedCornerShape(Radius.sm),
        color = effectiveBg,
        border = if (element.style == ContainerStyle.DEFAULT) null
            else BorderStroke(1.dp, fgColor.copy(alpha = 0.3f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            val iconVector = element.icon?.let { resolveIcon(it) }
            if (iconVector != null) {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    modifier = Modifier.size(12.dp),
                    tint = fgColor
                )
            }
            Text(
                text = element.title,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                fontWeight = FontWeight.Medium,
                color = fgColor
            )
        }
    }
}

internal fun resolveIcon(name: String): ImageVector? {
    return when (name.trim().lowercase()) {
        "external-link", "externallink", "link" -> FeatherIcons.ExternalLink
        "copy" -> FeatherIcons.Copy
        "clock" -> FeatherIcons.Clock
        "database" -> FeatherIcons.Database
        "bar-chart", "bar-chart-2" -> FeatherIcons.BarChart2
        "activity" -> FeatherIcons.Activity
        "help", "help-circle", "question" -> FeatherIcons.HelpCircle
        else -> null
    }
}

@Composable
internal fun resolveColor(color: CardColor, isSubtle: Boolean): Color {
    if (isSubtle && color == CardColor.Default) {
        return MaterialTheme.colorScheme.onSurfaceVariant
    }
    return when (color) {
        CardColor.Default -> MaterialTheme.colorScheme.onSurface
        CardColor.Subtle -> MaterialTheme.colorScheme.onSurfaceVariant
        CardColor.Accent -> MaterialTheme.colorScheme.primary
        CardColor.Good -> MaterialTheme.semanticColors.success
        CardColor.Warning -> MaterialTheme.semanticColors.warning
        CardColor.Attention -> MaterialTheme.colorScheme.error
        is CardColor.Custom -> parseHexColor(color.hex) ?: MaterialTheme.colorScheme.primary
    }
}

@Composable
internal fun resolveContainerColors(style: ContainerStyle): Pair<Color, Color> {
    return when (style) {
        ContainerStyle.SUBTLE -> Pair(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
        )
        ContainerStyle.EMPHASIS -> Pair(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f),
            MaterialTheme.colorScheme.outlineVariant
        )
        ContainerStyle.GOOD -> Pair(
            MaterialTheme.semanticColors.success.copy(alpha = 0.12f),
            MaterialTheme.semanticColors.success.copy(alpha = 0.3f)
        )
        ContainerStyle.WARNING -> Pair(
            MaterialTheme.semanticColors.warning.copy(alpha = 0.12f),
            MaterialTheme.semanticColors.warning.copy(alpha = 0.3f)
        )
        ContainerStyle.ATTENTION -> Pair(
            MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
            MaterialTheme.colorScheme.error.copy(alpha = 0.3f)
        )
        ContainerStyle.ACCENT -> Pair(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
            MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
        )
        ContainerStyle.DEFAULT -> Pair(
            Color.Transparent,
            Color.Transparent
        )
    }
}

internal fun Modifier.applyPadding(padding: CardPadding?): Modifier {
    if (padding == null || padding.isZero) return this
    return this.padding(
        start = padding.left.dp,
        top = padding.top.dp,
        end = padding.right.dp,
        bottom = padding.bottom.dp
    )
}

internal fun Modifier.applyMargin(margin: CardPadding?): Modifier {
    return applyPadding(margin)
}

internal fun Modifier.applyConstraints(
    minWidthDp: Int? = null,
    maxWidthDp: Int? = null,
    minHeightDp: Int? = null,
    maxHeightDp: Int? = null
): Modifier {
    var modifier = this
    if (minWidthDp != null || maxWidthDp != null) {
        modifier = modifier.widthIn(
            min = minWidthDp?.dp ?: Dp.Unspecified,
            max = maxWidthDp?.dp ?: Dp.Unspecified
        )
    }
    if (minHeightDp != null || maxHeightDp != null) {
        modifier = modifier.heightIn(
            min = minHeightDp?.dp ?: Dp.Unspecified,
            max = maxHeightDp?.dp ?: Dp.Unspecified
        )
    }
    return modifier
}

internal fun resolveFontSize(size: TextSize): TextUnit {
    return when (size) {
        TextSize.MICRO -> 10.sp
        TextSize.SMALL -> 12.sp
        TextSize.DEFAULT -> 14.sp
        TextSize.MEDIUM -> 16.sp
        TextSize.LARGE -> 18.sp
        TextSize.EXTRA_LARGE -> 22.sp
    }
}

internal fun resolveFontWeight(weight: TextWeight): FontWeight {
    return when (weight) {
        TextWeight.LIGHTER -> FontWeight.Light
        TextWeight.DEFAULT -> FontWeight.Normal
        TextWeight.BOLDER -> FontWeight.Bold
    }
}

internal fun resolveSpacing(spacing: SpacingSize): Dp {
    return when (spacing) {
        SpacingSize.NONE -> 0.dp
        SpacingSize.SMALL -> Spacing.xs
        SpacingSize.MEDIUM -> Spacing.sm
        SpacingSize.LARGE -> Spacing.md
    }
}

internal fun parseHexColor(hex: String): Color? {
    return runCatching {
        Color(android.graphics.Color.parseColor(hex))
    }.getOrNull()
}
