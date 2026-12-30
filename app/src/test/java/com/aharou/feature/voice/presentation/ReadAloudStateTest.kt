package com.aharou.feature.voice.presentation

import com.aharou.feature.settings.data.repository.VoiceTtsSettingsRepository
import com.aharou.feature.voice.data.TtsCache
import com.aharou.feature.voice.playback.PlaybackSession
import com.aharou.feature.voice.playback.SpeechPlayback
import com.aharou.feature.voice.tts.LoadedVoiceProfile
import com.aharou.feature.voice.tts.VoiceProfile
import com.aharou.feature.voice.tts.VoiceProfileStore
import com.aharou.feature.voice.tts.ZipVoiceTtsEngine
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadAloudStateTest {
    private val dispatcher = StandardTestDispatcher()
    private val playback = mockk<PlaybackSession>(relaxUnitFun = true)
    private val local = mockk<ZipVoiceTtsEngine>()
    private val store = mockk<VoiceProfileStore>()
    private val profile = VoiceProfile("sample", "sample", "", 16000, 0L)
    private lateinit var reader: ReadAloudViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val settings = mockk<VoiceTtsSettingsRepository>()
        every { settings.autoReadAloudFlow } returns flowOf(false)
        every { settings.chatVoiceModeFlow } returns flowOf(false)
        coEvery { settings.getVoice() } returns "local:sample"
        coEvery { store.load("sample") } returns LoadedVoiceProfile(profile, floatArrayOf())
        val hub = mockk<SpeechPlayback>()
        every { hub.newSession() } returns playback
        val cache = mockk<TtsCache>(relaxUnitFun = true)
        coEvery { cache.get(any()) } returns null
        reader = ReadAloudViewModel(settings, mockk(), hub, cache, store, local)
    }

    @After
    fun tearDown() {
        try {
            if (::reader.isInitialized) reader.stop()
            dispatcher.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun secondTapWhileSynthesizingStopsWithoutRestarting() {
        val result = CompletableDeferred<ByteArray>()
        coEvery { local.synthesize(any(), any(), any()) } coAnswers { result.await() }
        reader.toggle("one")
        dispatcher.scheduler.runCurrent()
        assertEquals(ReadAloudState.Synthesizing, reader.state.value)
        reader.toggle("one")
        result.complete(byteArrayOf())
        dispatcher.scheduler.runCurrent()
        assertNull(reader.currentText.value)
        assertEquals(ReadAloudState.Idle, reader.state.value)
        coVerify(exactly = 1) { local.synthesize(any(), any(), any()) }
        verify(exactly = 0) { playback.playOnce(any(), any()) }
    }

    @Test
    fun lateCompletionCannotClearReplayOfSameText() {
        val completions = mutableListOf<() -> Unit>()
        coEvery { local.synthesize(any(), any(), any()) } returns byteArrayOf()
        every { playback.playOnce(any(), capture(completions)) } returns Unit
        reader.toggle("one")
        dispatcher.scheduler.runCurrent()
        reader.toggle("one")
        assertEquals(ReadAloudState.Idle, reader.state.value)
        reader.toggle("one")
        dispatcher.scheduler.runCurrent()
        assertEquals(2, completions.size)
        completions.first().invoke()
        dispatcher.scheduler.runCurrent()
        assertEquals("one", reader.currentText.value)
        assertEquals(ReadAloudState.Playing, reader.state.value)
        completions.last().invoke()
        dispatcher.scheduler.runCurrent()
        assertNull(reader.currentText.value)
        assertEquals(ReadAloudState.Idle, reader.state.value)
    }

    @Test
    fun queuedStreamCompletionCannotClearReplacement() {
        val completions = mutableListOf<() -> Unit>()
        coEvery { store.load("sample") } returns LoadedVoiceProfile(profile.copy(cloudVoiceUri = "sample"), floatArrayOf())
        coEvery { playback.speakStreamed(any(), any(), capture(completions)) } returns true
        reader.toggle("one")
        dispatcher.scheduler.runCurrent()
        completions.single().invoke()
        reader.toggle("two")
        dispatcher.scheduler.runCurrent()
        assertEquals("two", reader.currentText.value)
        assertEquals(ReadAloudState.Playing, reader.state.value)
        completions.last().invoke()
        dispatcher.scheduler.runCurrent()
        assertEquals(ReadAloudState.Idle, reader.state.value)
    }
}
