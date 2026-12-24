package com.aharou.feature.agent.presentation.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.appMotion
import com.aharou.feature.agent.presentation.ChatMessagesState

@Composable
internal fun rememberMessageEntryDelays(sessionId: String?, state: ChatMessagesState): Map<String, Long> {
    val motion = MaterialTheme.appMotion
    if (!state.loaded || sessionId == null || sessionId != state.sessionId || state.hasNewer ||
        motion.durationEntrance == 0
    ) return emptyMap()
    val scheduler = remember(sessionId, state.windowId) { MessageEntryScheduler() }
    return remember(scheduler, state.messages) {
        scheduler.schedule(state.messages, motion.durationQuick, motion.durationEntrance)
    }
}

// 列表项回收时连同延迟一起取消；延迟中途离屏也不能在下次挂载时重播。
@Composable
internal fun Modifier.messageEntry(id: String, entryDelayMs: Long?): Modifier {
    val motion = MaterialTheme.appMotion
    if (motion.durationEntrance == 0) return this
    var consumed by rememberSaveable(id) { mutableStateOf(false) }
    val delayMs = remember(id) { entryDelayMs?.takeUnless { consumed } } ?: return this
    var finished by remember(id) { mutableStateOf(false) }
    if (finished) return this
    val progress = remember(id) { Animatable(0f) }
    LaunchedEffect(id) {
        consumed = true
        progress.animateTo(
            1f,
            tween(motion.durationEntrance, delayMillis = delayMs.toInt(), easing = motion.easeOut)
        )
        finished = true
    }
    return graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * Spacing.sm.toPx()
    }
}
