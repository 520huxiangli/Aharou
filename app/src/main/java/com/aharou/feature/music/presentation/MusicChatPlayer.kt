package com.aharou.feature.music.presentation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.pure.LrcLyrics
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.feature.music.playback.MusicPlaybackState

/**
 * 聊天输入框上方的播放器条：AI 用 music 工具放歌后出现，关闭（停止）后消失。
 */
@Composable
internal fun MusicChatPlayer(viewModel: MusicPlayerViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val track = state.track ?: return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val activeLyric = state.lyrics.getOrNull(LrcLyrics.activeLineIndex(state.lyrics, state.positionMs))?.text
    val subtitle = state.error?.let { stringResource(R.string.music_player_failed) }
        ?: activeLyric
        ?: track.artist?.takeIf { it.isNotBlank() }
        ?: if (state.isPlaying) stringResource(R.string.music_player_now_playing) else null

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
            .clickable { expanded = true },
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(Radius.md),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.MusicNote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(Spacing.sm))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.error != null) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            MusicToggleButton(state, iconSize = 20.dp, onClick = { viewModel.toggle() })
            IconButton(onClick = { viewModel.stop() }, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.music_player_close),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
    if (expanded) {
        MusicLyricsDialog(state = state, viewModel = viewModel, onDismiss = { expanded = false })
    }
}

@Composable
internal fun MusicToggleButton(
    state: MusicPlaybackState,
    iconSize: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val loading = if (state.isLoading) stringResource(R.string.filepreview_loading) else null
    val (icon, label) = when {
        state.error != null -> Icons.Filled.Refresh to R.string.chat_retry_action
        state.pauseOnToggle -> Icons.Filled.Pause to R.string.music_player_pause
        else -> Icons.Filled.PlayArrow to R.string.music_player_play
    }
    IconButton(
        onClick = onClick,
        modifier = modifier.semantics { if (loading != null) stateDescription = loading },
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (loading != null) {
                CircularProgressIndicator(
                    modifier = Modifier.size(iconSize + Spacing.md).clearAndSetSemantics {},
                    strokeWidth = 2.dp,
                )
            }
            Icon(
                imageVector = icon,
                contentDescription = stringResource(label),
                modifier = Modifier.size(iconSize),
            )
        }
    }
}
