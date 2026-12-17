package com.aharou.feature.voice.call

import android.content.Context
import android.content.pm.ApplicationInfo
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.voice.call.VoiceCallSession.State
import com.aharou.feature.voice.data.CloudSttClient
import com.aharou.feature.voice.data.OfflineAsrEngine
import com.aharou.feature.voice.data.RecordStartResult
import com.aharou.feature.voice.data.StreamingAsrEngine
import com.aharou.feature.voice.data.VoiceRecorder
import com.aharou.feature.voice.data.WakeWordEngine
import com.aharou.feature.voice.domain.VoiceModelManager
import com.aharou.feature.voice.playback.PlaybackSession
import com.aharou.feature.voice.playback.SpeechPlayback
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceCallSessionTest {
    private val dispatcher = StandardTestDispatcher()
    private val clock = dispatcher.scheduler
    private val runner = mockk<AgentTurnRunner>()
    private val recorder = mockk<VoiceRecorder>()
    private val engine = mockk<StreamingAsrEngine>()
    private val asr = mockk<StreamingAsrEngine.AsrSession>(relaxed = true)
    private val wakeEngine = mockk<WakeWordEngine>()
    private val wake = mockk<WakeWordEngine.WakeSession>(relaxed = true)
    private val playback = mockk<PlaybackSession>(relaxUnitFun = true)
    private val speaking = MutableStateFlow(false)
    private val callbacks = mutableListOf<(FloatArray) -> Unit>()
    private var recording = false
    private lateinit var call: VoiceCallSession

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        val context = mockk<Context>()
        every { context.getString(any()) } returns "prompt"
        every { context.applicationInfo } returns ApplicationInfo()
        val hub = mockk<SpeechPlayback>()
        every { hub.newSession() } returns playback
        every { playback.currentText } returns MutableStateFlow("")
        every { playback.pendingCount } returns MutableStateFlow(0)
        every { playback.isSpeaking } returns speaking
        val models = mockk<VoiceModelManager>()
        every { models.isReady(any()) } returns true
        every { models.modelDir(any()) } returns File("models")
        coEvery { models.ensureModel(any(), any(), any()) } returns File("models")
        val offline = mockk<OfflineAsrEngine>()
        coEvery { offline.warmUp(any()) } just Runs
        coEvery { engine.warmUp(any()) } just Runs
        coEvery { engine.startSession(any(), any()) } returns asr
        coEvery { wakeEngine.startSession(any(), any(), any()) } returns wake
        val cloud = mockk<CloudSttClient>()
        coEvery { cloud.transcribe(any()) } returns "command"
        coEvery { runner.ensureSession(any()) } returns "session"
        every { runner.run(any()) } returns flowOf(AgentEvent.AssistantText("reply"))
        every { recorder.isRecording } answers { recording }
        every { recorder.start(any(), forCall = true) } answers {
            check(!recording)
            callbacks.add(firstArg())
            recording = true
            RecordStartResult.Started
        }
        every { recorder.stop() } answers {
            recording = false
            floatArrayOf()
        }
        call = VoiceCallSession(
            runner, hub, engine, offline, cloud, wakeEngine, models, recorder,
            mockk(relaxed = true), mockk(relaxed = true), context,
        )
    }

    @After
    fun tearDown() {
        try {
            if (::call.isInitialized) call.stop()
            clock.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun advance(ms: Long) {
        clock.advanceTimeBy(ms)
        clock.runCurrent()
    }

    @Test
    fun muteDuringRing_waitsForExplicitResumeAndIgnoresAnObsoleteResume() {
        call.start("workspace")
        clock.runCurrent()
        assertEquals(State.Preparing, call.state.value)
        call.setMuted(true)
        advance(1_500)
        assertEquals(State.Listening, call.state.value)
        call.setMuted(false)
        call.setMuted(true)
        clock.runCurrent()
        assertTrue(callbacks.isEmpty())
        coVerify(exactly = 0) { engine.startSession(any(), any()) }
        call.setMuted(false)
        clock.runCurrent()
        assertTrue(recording)
        assertEquals(1, callbacks.size)
    }

    @Test
    fun muteDuringAllocation_releasesLateSessionAndRejectsOldPcmAfterResume() {
        val late = mockk<StreamingAsrEngine.AsrSession>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        coEvery { engine.startSession(any(), any()) } coAnswers {
            gate.await()
            late
        }
        call.start("workspace")
        advance(1_500)
        coVerify(exactly = 1) { engine.startSession(any(), any()) }
        call.setMuted(true)
        gate.complete(Unit)
        clock.runCurrent()
        verify(exactly = 1) { late.release() }
        assertTrue(callbacks.isEmpty())
        coEvery { engine.startSession(any(), any()) } returns asr
        call.setMuted(false)
        clock.runCurrent()
        val old = callbacks.single()
        call.setMuted(true)
        assertFalse(recording)
        verify(exactly = 1) { asr.release() }
        old(floatArrayOf(1f))
        val fresh = mockk<StreamingAsrEngine.AsrSession>(relaxed = true)
        coEvery { engine.startSession(any(), any()) } returns fresh
        call.setMuted(false)
        clock.runCurrent()
        old(floatArrayOf(2f))
        verify(exactly = 0) { asr.feed(any()) }
        verify(exactly = 0) { fresh.feed(any()) }
        callbacks.last()(floatArrayOf(3f))
        verify(exactly = 1) { fresh.feed(any()) }
    }

    @Test
    fun muteWhileThinking_speechFinishesWithoutReopeningMicrophone() {
        every { asr.feed(any()) } returns "command"
        every { asr.isEndpoint() } returns true
        call.start("workspace")
        advance(1_500)
        callbacks.single()(floatArrayOf(1f))
        assertEquals(State.Thinking, call.state.value)
        call.setMuted(true)
        speaking.value = true
        clock.runCurrent()
        assertEquals(State.Speaking, call.state.value)
        assertFalse(recording)
        call.setMuted(false)
        clock.runCurrent()
        assertFalse(recording)
        call.setMuted(true)
        speaking.value = false
        clock.runCurrent()
        assertEquals(State.Listening, call.state.value)
        assertEquals(1, callbacks.size)
        assertFalse(recording)
        call.setMuted(false)
        clock.runCurrent()
        assertEquals(2, callbacks.size)
    }

    @Test
    fun mutedWakeInitialization_releasesLateKeywordSessionAndResumesStandby() {
        val gate = CompletableDeferred<Unit>()
        val late = mockk<WakeWordEngine.WakeSession>(relaxed = true)
        coEvery { wakeEngine.startSession(any(), any(), any()) } coAnswers {
            gate.await()
            late
        }
        call.start("workspace", wakeMode = true)
        clock.runCurrent()
        coVerify(exactly = 1) { wakeEngine.startSession(any(), any(), any()) }
        call.setMuted(true)
        gate.complete(Unit)
        clock.runCurrent()
        verify(exactly = 1) { late.release() }
        assertTrue(callbacks.isEmpty())
        assertEquals(State.WakeListening, call.state.value)
        coEvery { wakeEngine.startSession(any(), any(), any()) } returns wake
        call.setMuted(false)
        clock.runCurrent()
        callbacks.single()(floatArrayOf(1f))
        verify(exactly = 1) { wake.feed(any()) }
        coVerify(exactly = 0) { engine.startSession(any(), any()) }
    }

    @Test
    fun mutedWakeMode_manualListenShowsMuteControlWithoutTurningOnMicrophone() {
        call.start("workspace", wakeMode = true)
        clock.runCurrent()
        assertEquals(State.WakeListening, call.state.value)
        call.setMuted(true)
        verify(exactly = 1) { wake.release() }
        callbacks.single()(floatArrayOf(1f))
        verify(exactly = 0) { wake.feed(any()) }
        call.triggerListen()
        clock.runCurrent()
        assertEquals(State.Listening, call.state.value)
        assertTrue(call.muted.value)
        assertFalse(recording)
        coVerify(exactly = 0) { engine.startSession(any(), any()) }
        call.setMuted(false)
        clock.runCurrent()
        assertTrue(recording)
        coVerify(exactly = 1) { engine.startSession(any(), any()) }
    }

    @Test
    fun wakeHitThenMuteBeforeDispatch_dropsPreRollAndRestoresOnlyTheRequestedEngine() {
        every { wake.feed(any()) } returns "wake"
        call.start("workspace", wakeMode = true)
        clock.runCurrent()
        callbacks.single()(floatArrayOf(1f))
        call.setMuted(true)
        call.setMuted(false)
        clock.runCurrent()
        assertEquals(State.Listening, call.state.value)
        assertTrue(recording)
        coVerify(exactly = 1) { wakeEngine.startSession(any(), any(), any()) }
        coVerify(exactly = 1) { engine.startSession(any(), any()) }
        verify(exactly = 0) { asr.feed(any()) }
    }

    @Test
    fun mutedHangUpDuringWakeAck_doesNotReturnToRecognitionWhenAckFinishes() {
        call.start("workspace", wakeMode = true)
        clock.runCurrent()
        call.triggerListen()
        speaking.value = true
        advance(1_200)
        assertEquals(State.Speaking, call.state.value)
        call.setMuted(true)
        call.hangUp()
        clock.runCurrent()
        speaking.value = false
        clock.runCurrent()
        assertEquals(State.WakeListening, call.state.value)
        assertFalse(recording)
        assertEquals(1, callbacks.size)
        call.setMuted(false)
        clock.runCurrent()
        assertTrue(recording)
        coVerify(exactly = 2) { wakeEngine.startSession(any(), any(), any()) }
        coVerify(exactly = 1) { engine.startSession(any(), any()) }
    }
}
