package com.aharou.feature.music.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.music.playback.MusicPlaybackController
import com.aharou.feature.music.playback.MusicPlaybackState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@HiltViewModel
internal class MusicPlayerViewModel @Inject constructor(
    private val controller: MusicPlaybackController,
) : ViewModel() {

    val state: StateFlow<MusicPlaybackState> = controller.state

    fun toggle() = viewModelScope.launch { controller.toggle() }

    fun stop() = viewModelScope.launch { controller.stop() }

    fun seekTo(positionMs: Long) = viewModelScope.launch { controller.seekTo(positionMs) }

    fun next() = viewModelScope.launch { controller.next() }

    fun previous() = viewModelScope.launch { controller.previous() }

    fun currentPositionMs(): Long = controller.currentPositionMs()
}
