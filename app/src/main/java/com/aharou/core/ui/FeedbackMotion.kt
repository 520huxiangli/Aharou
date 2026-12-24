package com.aharou.core.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.aharou.core.theme.appMotion

@Composable
internal fun Modifier.pressFeedback(onClick: () -> Unit): Modifier {
    val motion = MaterialTheme.appMotion
    if (motion.durationQuick == 0) return clickable(onClick = onClick)
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = tween(motion.durationQuick, easing = motion.easeOut),
        label = "row-press"
    )
    return clickable(interactionSource = interactions, indication = LocalIndication.current, onClick = onClick)
        .graphicsLayer { scaleX = scale; scaleY = scale }
}

// 只更新当前内容的绘制层；保留两份过渡内容会让原生视图被两个宿主争抢。
@Composable
internal fun Modifier.fadeOnChange(target: Any?): Modifier {
    val motion = MaterialTheme.appMotion
    val opacity = remember(target) { Animatable(if (motion.durationStandard == 0) 1f else 0.8f) }
    LaunchedEffect(opacity, motion) {
        if (motion.durationStandard == 0) opacity.snapTo(1f)
        else opacity.animateTo(1f, tween(motion.durationStandard, easing = motion.easeOut))
    }
    if (motion.durationStandard == 0) return this
    return graphicsLayer { alpha = opacity.value }
}
