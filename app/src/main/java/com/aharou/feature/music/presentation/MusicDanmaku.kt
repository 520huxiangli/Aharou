package com.aharou.feature.music.presentation

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.aharou.core.pure.LrcLyrics
import com.aharou.feature.music.playback.MusicPlaybackState
import kotlinx.coroutines.isActive

private const val DANMAKU_LIFE_MS = 6_500L

/**
 * 歌词弹幕：每行歌词到点从右往左飘过。
 * 进度在绘制阶段按帧读取，不把整页重组拖进每一帧。
 */
@Composable
internal fun MusicDanmaku(
    state: MusicPlaybackState,
    viewModel: MusicPlayerViewModel,
    modifier: Modifier = Modifier,
) {
    val lines = state.lyrics
    if (lines.isEmpty()) return
    val textMeasurer = rememberTextMeasurer()
    val baseStyle = MaterialTheme.typography.titleMedium
    val activeColor = MaterialTheme.colorScheme.primary
    val normalColor = MaterialTheme.colorScheme.onSurface
    val layouts = remember(lines) { HashMap<Int, TextLayoutResult>() }
    var frame by remember { mutableLongStateOf(0L) }

    LaunchedEffect(state.isPlaying) {
        if (!state.isPlaying) return@LaunchedEffect
        while (isActive) {
            withFrameNanos { frame = it }
        }
    }

    Canvas(modifier) {
        frame
        val position = viewModel.currentPositionMs()
        val activeIndex = LrcLyrics.activeLineIndex(lines, position)
        val padding = 8.dp.toPx()
        val laneHeight = 44.dp.toPx()
        val lanes = ((size.height - padding * 2) / laneHeight).toInt().coerceIn(1, 5)
        for (index in lines.indices) {
            val elapsed = position - lines[index].timeMs
            if (elapsed < 0 || elapsed > DANMAKU_LIFE_MS) continue
            val layout = layouts.getOrPut(index) {
                textMeasurer.measure(AnnotatedString(lines[index].text), baseStyle, maxLines = 1)
            }
            val progress = elapsed.toFloat() / DANMAKU_LIFE_MS
            val width = layout.size.width.toFloat()
            val x = size.width - progress * (size.width + width)
            val lane = index % lanes
            drawText(
                textLayoutResult = layout,
                color = if (index == activeIndex) activeColor else normalColor,
                topLeft = Offset(x, padding + lane * laneHeight),
            )
        }
    }
}
