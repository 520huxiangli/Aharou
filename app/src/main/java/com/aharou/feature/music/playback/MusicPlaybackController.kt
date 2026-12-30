package com.aharou.feature.music.playback

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.aharou.core.pure.LrcLyrics
import com.aharou.core.pure.LyricLine
import com.aharou.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** 一首内置播放器曲目；lyrics 可以是 LRC 也可以是纯文本歌词。 */
data class MusicTrack(
    val source: String,
    val title: String,
    val artist: String? = null,
    val lyrics: String? = null,
)

data class MusicPlaybackState(
    val track: MusicTrack? = null,
    val queueSize: Int = 0,
    val queueIndex: Int = 0,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lyrics: List<LyricLine> = emptyList(),
    val error: String? = null,
    val pauseOnToggle: Boolean = false,
) {
    val hasNext: Boolean get() = queueIndex < queueSize - 1
    val hasPrevious: Boolean get() = queueIndex > 0
}

internal fun MusicPlaybackState.withPlayerStatus(player: Player): MusicPlaybackState {
    val phase = player.playbackState
    // 缓冲时还没出声，结束或失败时 playWhenReady 又可能仍为真。
    val pendingPlay = error == null && player.playWhenReady &&
        (phase == Player.STATE_BUFFERING || phase == Player.STATE_READY)
    return copy(
        isPlaying = player.isPlaying,
        isLoading = pendingPlay && phase == Player.STATE_BUFFERING,
        pauseOnToggle = pendingPlay,
    )
}

internal fun Player.resumeTrack() {
    if (playbackState == Player.STATE_ENDED) seekTo(0L)
    if (playbackState == Player.STATE_IDLE) prepare()
    play()
}

/**
 * 应用自带的音乐播放器：被 AI 的 music 工具与聊天页播放器界面共同使用。
 *
 * 只持有进程内的 ExoPlayer，不做前台服务；与插件音乐播放器并存时由系统音频焦点互相让路。
 */
@Singleton
class MusicPlaybackController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    baseClient: OkHttpClient,
) {
    private companion object {
        const val TAG = "MusicPlaybackController"
        const val POSITION_TICK_MS = 250L
        const val MEDIA_READ_TIMEOUT_SECONDS = 30L
    }

    private val mediaClient = baseClient.newBuilder()
        .readTimeout(MEDIA_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
    private val mediaSourceFactory = DefaultMediaSourceFactory(OkHttpDataSource.Factory(mediaClient))

    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ExoPlayer? = null
    private var queue: List<MusicTrack> = emptyList()
    private var ticker: Job? = null

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val p = player ?: return
            _state.value = _state.value.withPlayerStatus(p)
            if (isPlaying) startTicker() else stopTicker()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val p = player ?: return
            _state.value = _state.value.withPlayerStatus(p)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = player ?: return
            val duration = durationOf(p)
            if (playbackState == Player.STATE_READY) refreshLyrics(_state.value.track, duration)
            _state.value = _state.value.withPlayerStatus(p).copy(
                durationMs = if (duration > 0) duration else _state.value.durationMs,
                positionMs = p.currentPosition.coerceAtLeast(0L),
            )
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val p = player ?: return
            val index = p.currentMediaItemIndex
            if (index !in queue.indices) return
            publishTrack(index, keepError = false)
        }

        override fun onPlayerError(error: PlaybackException) {
            FileLogger.w(TAG, "播放失败: ${error.errorCodeName} ${error.message.orEmpty()}")
            _state.value = _state.value.copy(
                isPlaying = false,
                isLoading = false,
                pauseOnToggle = false,
                error = error.message?.take(200) ?: error.errorCodeName,
            )
        }
    }

    suspend fun play(
        track: MusicTrack,
        queue: List<MusicTrack> = listOf(track),
        index: Int = 0,
        loop: Boolean = false,
    ) {
        withContext(Dispatchers.Main.immediate) {
            val safeQueue = queue.ifEmpty { listOf(track) }
            val target = index.coerceIn(0, safeQueue.lastIndex)
            val p = ensurePlayer()
            this@MusicPlaybackController.queue = safeQueue
            p.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            stopTicker()
            p.setMediaItems(safeQueue.map { mediaItem(it) }, target, 0L)
            publishTrack(target, keepError = false)
            _state.value = _state.value.copy(durationMs = 0L)
            p.prepare()
            p.play()
            _state.value = _state.value.withPlayerStatus(p)
        }
    }

    suspend fun pause() = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        p.pause()
        stopTicker()
        _state.value = _state.value.withPlayerStatus(p)
    }

    suspend fun resume() = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        _state.value = _state.value.copy(error = null)
        p.resumeTrack()
        _state.value = _state.value.withPlayerStatus(p)
    }

    suspend fun toggle() = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        if (_state.value.withPlayerStatus(p).pauseOnToggle) pause() else resume()
    }

    /** 停止并清空当前曲目，聊天里的播放器条随之消失。 */
    suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        stopTicker()
        val p = player
        runCatching {
            p?.stop()
            p?.clearMediaItems()
        }.onFailure { FileLogger.w(TAG, "停止播放失败: ${it.javaClass.simpleName}") }
        queue = emptyList()
        _state.value = MusicPlaybackState()
    }

    suspend fun seekTo(positionMs: Long) = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        val duration = durationOf(p)
        val target = if (duration > 0) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        p.seekTo(target)
        _state.value = _state.value.copy(positionMs = target)
    }

    suspend fun next() = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        if (!p.hasNextMediaItem()) return@withContext
        p.seekToNextMediaItem()
    }

    suspend fun previous() = withContext(Dispatchers.Main.immediate) {
        val p = player ?: return@withContext
        if (!p.hasPreviousMediaItem()) return@withContext
        p.seekToPreviousMediaItem()
    }

    /** 供歌词弹幕逐帧读取；只允许主线程调用，其他线程退回到最近一次发布的进度。 */
    fun currentPositionMs(): Long {
        if (Looper.myLooper() != Looper.getMainLooper()) return _state.value.positionMs
        val p = player ?: return _state.value.positionMs
        return runCatching { p.currentPosition.coerceAtLeast(0L) }.getOrDefault(_state.value.positionMs)
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLooper(Looper.getMainLooper())
            .build()
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            /* handleAudioFocus = */ true,
        )
        p.setHandleAudioBecomingNoisy(true)
        p.addListener(listener)
        player = p
        return p
    }

    private fun mediaItem(track: MusicTrack): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .build()
        return MediaItem.Builder()
            .setUri(Uri.parse(track.source))
            .setMediaMetadata(metadata)
            .build()
    }

    private fun publishTrack(index: Int, keepError: Boolean) {
        val track = queue.getOrNull(index) ?: return
        _state.value = _state.value.copy(
            track = track,
            queueIndex = index,
            queueSize = queue.size,
            positionMs = 0L,
            error = if (keepError) _state.value.error else null,
            lyrics = LrcLyrics.parse(track.lyrics.orEmpty()),
        )
    }

    private fun refreshLyrics(track: MusicTrack?, durationMs: Long) {
        val raw = track?.lyrics ?: return
        val parsed = LrcLyrics.parse(raw, fallbackDurationMs = durationMs)
        if (parsed != _state.value.lyrics) _state.value = _state.value.copy(lyrics = parsed)
    }

    private fun durationOf(p: ExoPlayer): Long {
        val duration = runCatching { p.duration }.getOrDefault(C.TIME_UNSET)
        return if (duration == C.TIME_UNSET || duration < 0) 0L else duration
    }

    private fun startTicker() {
        stopTicker()
        ticker = scope.launch {
            while (isActive) {
                val p = player ?: break
                if (!p.isPlaying) break
                _state.value = _state.value.copy(
                    positionMs = p.currentPosition.coerceAtLeast(0L),
                    durationMs = durationOf(p).takeIf { it > 0 } ?: _state.value.durationMs,
                )
                delay(POSITION_TICK_MS)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }
}
