package com.aharou.core.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.appMotion
import com.aharou.core.theme.semanticColors
import kotlin.math.roundToInt

/**
 * iOS 风分段控件：中性灰轨道 + 白色（深色下为抬起灰）滑块，选中时滑块滑到对应一段。
 *
 * 不用主题色填充，让它与下方的扫描式列表协调，只靠中性色与轻阴影表现层次。
 * 侧边栏顶部与 MCP 编辑弹窗共用同一份，切换手感保持一致。
 *
 * [enabled] == false 时锁定当前选中段：整体置灰且不可点击（用于创建后不可更改的选项，
 * 如容器的本地/远程模式），滑块仍停留在选中位置以展示当前值。
 */
@Composable
fun SegmentedTabs(
    selected: Int,
    labels: List<String>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    if (labels.isEmpty()) return
    val active = selected.coerceIn(labels.indices)
    val motion = MaterialTheme.appMotion
    val position by animateFloatAsState(
        targetValue = active.toFloat(),
        animationSpec = tween(motion.durationStandard, easing = motion.easeOut),
        label = "segmented-thumb"
    )
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val trackColor = MaterialTheme.semanticColors.mutedSurface
    val thumbColor = if (dark) MaterialTheme.semanticColors.capsuleSurface else MaterialTheme.semanticColors.cardSurface

    Layout(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = LocalViewConfiguration.current.minimumTouchTargetSize.height)
            .clip(RoundedCornerShape(Radius.mdLarge))
            .background(trackColor)
            .alpha(if (enabled) 1f else 0.55f)
            .selectableGroup(),
        content = {
            Surface(
                modifier = Modifier.padding(Spacing.xs),
                shape = RoundedCornerShape(Radius.sm),
                color = thumbColor,
                shadowElevation = 2.dp,
                content = {}
            )
            labels.forEachIndexed { index, label ->
                val isSelected = active == index
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(Radius.sm))
                        // 不用 ripple：选中滑块位移已是反馈，残留的深色阴影反而扎眼。
                        // 锁定（enabled = false）时仍用 selectable 而不是去掉点击语义：
                        // 这样读屏既能听到当前选中哪一段，也能知道它现在是停用状态。
                        .selectable(
                            selected = isSelected,
                            enabled = enabled,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(index) }
                        .padding(Spacing.sm),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    ) { children, constraints ->
        val tabs = children.drop(1)
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else {
            constraints.constrainWidth(tabs.maxOf { it.maxIntrinsicWidth(Constraints.Infinity) } * tabs.size)
        }
        // 滑块和热区共用像素边界；滚动容器不限制高度，取换行后最高的标签。
        fun edge(index: Float) = (width * (index / tabs.size)).roundToInt()
        fun tabWidth(index: Int) = edge(index + 1f) - edge(index.toFloat())
        val height = constraints.constrainHeight(tabs.indices.maxOf { tabs[it].minIntrinsicHeight(tabWidth(it)) })
        val thumb = children.first().measure(Constraints.fixed(tabWidth(active), height))
        val items = tabs.mapIndexed { i, tab -> tab.measure(Constraints.fixed(tabWidth(i), height)) }
        layout(width, height) {
            thumb.placeRelative(edge(position).coerceIn(0, width - thumb.width), 0)
            items.forEachIndexed { i, item -> item.placeRelative(edge(i.toFloat()), 0) }
        }
    }
}
