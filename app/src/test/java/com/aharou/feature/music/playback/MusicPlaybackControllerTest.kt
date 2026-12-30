package com.aharou.feature.music.playback

import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPlaybackControllerTest {
    private val player = mockk<Player>(relaxUnitFun = true)

    @Test
    fun bufferingCanPauseWithoutReportingActualPlayback() {
        every { player.playbackState } returns Player.STATE_BUFFERING
        every { player.playWhenReady } returns true
        every { player.isPlaying } returns false
        val buffering = MusicPlaybackState().withPlayerStatus(player)
        assertTrue(buffering.pauseOnToggle)
        assertTrue(buffering.isLoading)
        assertFalse(buffering.isPlaying)

        every { player.playWhenReady } returns false
        val paused = buffering.withPlayerStatus(player)
        assertFalse(paused.pauseOnToggle)
        assertFalse(paused.isLoading)
        assertFalse(paused.isPlaying)
        player.resumeTrack()
        verify { player.play() }
        verify(exactly = 0) { player.prepare() }
        verify(exactly = 0) { player.seekTo(any<Long>()) }
    }

    @Test
    fun readyAfterPauseWaitsForExplicitPlayback() {
        every { player.playbackState } returns Player.STATE_READY
        every { player.playWhenReady } returns false
        every { player.isPlaying } returns false
        val paused = MusicPlaybackState().withPlayerStatus(player)
        assertFalse(paused.pauseOnToggle)
        assertFalse(paused.isPlaying)
        every { player.playWhenReady } returns true
        every { player.isPlaying } returns true
        val playing = paused.withPlayerStatus(player)
        assertTrue(playing.pauseOnToggle)
        assertTrue(playing.isPlaying)
        assertFalse(playing.isLoading)
    }

    @Test
    fun endedWithPlayIntentRewindsInsteadOfPausing() {
        every { player.playbackState } returns Player.STATE_ENDED
        every { player.playWhenReady } returns true
        every { player.isPlaying } returns false
        val ended = MusicPlaybackState().withPlayerStatus(player)
        assertFalse(ended.pauseOnToggle)
        assertFalse(ended.isLoading)
        player.resumeTrack()
        verifyOrder {
            player.seekTo(0L)
            player.play()
        }
    }

    @Test
    fun errorOverridesPendingPlaybackAndIdleRetryPreparesAgain() {
        every { player.playbackState } returns Player.STATE_BUFFERING
        every { player.playWhenReady } returns true
        every { player.isPlaying } returns false
        val failed = MusicPlaybackState(error = "failed").withPlayerStatus(player)
        assertFalse(failed.pauseOnToggle)
        assertFalse(failed.isLoading)
        every { player.playbackState } returns Player.STATE_IDLE
        assertFalse(failed.withPlayerStatus(player).pauseOnToggle)
        player.resumeTrack()
        verifyOrder {
            player.prepare()
            player.play()
        }
    }
}
