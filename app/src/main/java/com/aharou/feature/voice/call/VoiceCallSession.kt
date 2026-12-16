package com.aharou.feature.voice.call

import android.content.pm.ApplicationInfo
import android.content.Context
import android.os.SystemClock
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.runner.AgentTurnRequest
import com.aharou.feature.agent.domain.runner.AgentTurnRunner
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.voice.data.CloudSttClient
import com.aharou.feature.voice.data.OfflineAsrEngine
import com.aharou.feature.voice.data.RecordStartResult
import com.aharou.feature.voice.data.StreamingAsrEngine
import com.aharou.feature.voice.data.VoiceAudioSession
import com.aharou.feature.voice.data.VoiceRecorder
import com.aharou.feature.voice.data.VoiceSoundEffects
import com.aharou.feature.voice.data.WakeWordEngine
import com.aharou.feature.voice.domain.VoiceModelManager
import com.aharou.feature.voice.domain.VoiceModels
import com.aharou.feature.voice.domain.VoiceWakeWord
import com.aharou.feature.voice.playback.SpeechPlayback
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 免手通话的回合编排：听 → 想 → 说 → 再听，直到挂断。
 *
 * 只在服务进程里跑，不依赖任何界面作用域，所以是 [Singleton] 而非 ViewModel。
 * 消息的落库与历史组装全部交给 [AgentTurnRunner]，这里只管节奏。
 *
 * 三条硬约束：
 *  - **出声期间也收音，但不喂识别**：只拿来做开口打断的能量检测。直接喂识别会把
 *    自己的播报听成用户输入，形成自问自答；回声消除在 [VoiceRecorder] 那边挂。
 *  - **播报走自己那一路 [SpeechPlayback] 会话**：一轮回复可能很长，边合成边念、能被打断；
 *    会话是通话独占的，朗读那边怎么播都掐不断这里的队列。
 *  - **唤醒词监听与识别不共用引擎**：唤醒跑 3.3M 的小模型（[WakeWordEngine]），
 *    唤醒后才换 160M 的识别模型——常驻监听才不至于把电吃光。
 */
@Singleton
internal class VoiceCallSession @Inject constructor(
    private val agentTurnRunner: AgentTurnRunner,
    private val playbackHub: SpeechPlayback,
    private val asrEngine: StreamingAsrEngine,
    private val offlineAsrEngine: OfflineAsrEngine,
    private val cloudStt: CloudSttClient,
    private val wakeEngine: WakeWordEngine,
    private val modelManager: VoiceModelManager,
    private val recorder: VoiceRecorder,
    private val soundEffects: VoiceSoundEffects,
    private val audioSession: VoiceAudioSession,
    @param:ApplicationContext private val context: Context,
) {

    enum class State { Idle, Preparing, WakeListening, Listening, Thinking, Speaking }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** 通话独占的播报会话：自己的队列与打断代号，与朗读互不干扰。 */
    private val playback = playbackHub.newSession()

    private val _state = MutableStateFlow(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 边说边出的实时识别文本，供界面显示；不在收音时为空串。 */
    private val _liveText = MutableStateFlow("")

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _muted = MutableStateFlow(false)

    /** 是否已静音：停掉录音，话筒指示器也跟着灭，不是只把声音丢掉。 */
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    /** 唤醒词命中时的回调，供桌宠给视觉/触觉反馈。 */
    @Volatile
    var onWakeDetected: (() -> Unit)? = null

    /**
     * 当前该摆在胶囊上的台词：优先它正在说的，其次你正在说的（边说边出的识别文本）。
     * 通话是一来一回，同一时刻只需要显示正在开口的那一方。
     */
    val displayText: StateFlow<String> = combine(playback.currentText, _liveText) { speaking, live ->
        speaking.ifBlank { live }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), "")

    /**
     * 音频回调线程与主线程共用的锁。
     *
     * 录音回调在独立线程里 feed，而引擎切换（释放旧 session、建新 session）在主线程。
     * 两边一旦重置，native 对象会被一边 release 一边 getResult，直接 abort
     * （实测：std::length_error: vector，栈在 OnlineRecognizer.getResult）。
     * 所有「碰 session」与「改 state」的地方都要拿这把锁，顺序天然对齐。
     */
    private val audioLock = Any()

    private var asrSession: StreamingAsrEngine.AsrSession? = null
    private var wakeSession: WakeWordEngine.WakeSession? = null
    private var pendingListen: State? = null
    private var listenRequest = 0L
    private var recordingGeneration = 0L
    private var startJob: Job? = null
    private var ongoingTurn: Job? = null
    private var ackJob: Job? = null
    private var listenTimeoutJob: Job? = null

    /** 没有人说话时的计时：先问一句，再挂断。 */
    private var silenceJob: Job? = null
    private var sessionId: String = ""

    /** 唤醒监听模式：一回合结束后回到听唤醒词，而不是继续收音。 */
    private var wakeMode = false

    /** 整场通话只响一次「接通」音，避免每回合重听都响。 */
    private var connectTonePlayed = false

    /**
     * 滚动缓冲：唤醒词命中前的最后一段音频。
     *
     * 「小染小染，帮我打开抖音」是一句连说，而 KWS 要听完整个词才报命中——
     * 等它报出来时，「帮我」已经进了这段缓冲。换识别引擎时把它补喂过去，那几个字才不会丢。
     */
    private val preRoll = ArrayDeque<FloatArray>()
    private var preRollSamples = 0

    /**
     * 本次聆听累计的整句 PCM，停顿后交给离线模型重新识别。
     *
     * 流式模型为了实时只能看左侧上下文，准头差；整句音频留着，让 [OfflineAsrEngine]
     * 用 SenseVoice 重跑一遍取更准的文本。上限 [UTTERANCE_MAX_SAMPLES] 封顶，防止没人说话时无限增长。
     */
    private val utterance = ArrayList<FloatArray>()
    private var utteranceSamples = 0

    /** 开口打断检测器；每场通话新建，整场判定回声消不掉后不会自行恢复。 */
    private var bargeIn = BargeInDetector()

    /**
     * 思考与播报期间最近一小段的音频。
     *
     * 检测到打断时用户往往已经说了半句，命中后把它塞进 [preRoll] 补喂给新识别会话，
     * 否则「等一下」这类词的开头会被切掉。
     */
    private val bargeBuffer = ArrayDeque<FloatArray>()
    private var bargeSamples = 0

    /** 本轮提交时刻，用来给打断留出尾音宽限。 */
    private var turnStartedAt = 0L

    /** 本轮已经被打断：在下一轮提交前不再检测，否则那句话会连着触发好几次。 */
    @Volatile
    private var turnInterrupted = false

    /** 应答音的轮换下标。 */
    private var fillerIndex = 0
    private var fillersWarmed = false

    /** 唤醒监听期的音频缓冲，仅调试构建用于落盘；见 [rememberWakeAudio]。 */
    private val wakeAudio = ArrayList<FloatArray>()
    private var wakeAudioSamples = 0
    private val wakeAudioLock = Any()

    /** 唤醒监听期每积累这么多秒就落一份音频，用于诊断「麦克风到底收到什么」。 */
    private val wakeDumpSeconds = 5

    /**
     * 开始通话。
     *
     * @param wakeMode true 时先只跑唤醒词检测，喊出唤醒词才转入识别。
     *
     * 工作区为空（还没开过工作区）时直接失败——容器挂载点都没定，跑了也没地方落。
     */
    fun start(workspacePath: String, wakeMode: Boolean = false) {
        if (_state.value != State.Idle || startJob?.isActive == true) return
        this.wakeMode = wakeMode
        connectTonePlayed = false
        bargeIn = BargeInDetector()
        fillersWarmed = false
        turnInterrupted = false
        _error.value = null
        startJob = scope.launch {
            val path = workspacePath.ifBlank { agentTurnRunner.currentWorkspacePath() }
            if (path.isBlank()) {
                _error.value = "NO_WORKSPACE"
                setState(State.Idle, "无工作区，放弃启动")
                return@launch
            }
            setState(State.Preparing, "start(): 建会话")
            val session = runCatching { agentTurnRunner.ensureSession(path) }
                .getOrElse {
                    if (!isActive) return@launch
                    FileLogger.e(TAG, "取通话会话失败", it)
                    ""
                }
            if (!isActive) return@launch
            sessionId = session
            if (sessionId.isBlank()) {
                _error.value = "NO_SESSION"
                setState(State.Idle, "会话创建失败")
                return@launch
            }
            // 进通话音频模式：开扬声器 + 让系统按通话链路处理音频（这是系统回声消除的前提）。
            // 位置在这里而不是 start() 入口：上面几条失败路径直接回 Idle，不进 teardown，
            // 提前进模式就会退了没人退。
            audioSession.enterCommunicationMode()
            if (wakeMode) {
                // 三个模型全部提前预热。识别器首次加载要 4 秒多，拖到唤醒词命中才加载的话，
                // 这几秒里录音还没开，用户接着说的指令会被整段丢掉（实测空窗 4.2s）。
                scope.launch {
                    runCatching {
                        modelManager.ensureModel(VoiceModels.ASR_ZH, allowDownload = false)
                        asrEngine.warmUp(modelManager.modelDir(VoiceModels.ASR_ZH))
                        FileLogger.i(TAG, "流式识别器预热完成")
                    }.onFailure { FileLogger.w(TAG, "流式识别器预热失败", it) }
                }
                scope.launch {
                    runCatching {
                        modelManager.ensureModel(VoiceModels.ASR_ZH_OFFLINE, allowDownload = false)
                        offlineAsrEngine.warmUp(modelManager.modelDir(VoiceModels.ASR_ZH_OFFLINE))
                        FileLogger.i(TAG, "离线识别器预热完成")
                    }.onFailure { FileLogger.w(TAG, "离线识别器预热失败", it) }
                }
                beginListening(wake = true)
            } else {
                // 先响一下再接：秒接像那头根本没人
                soundEffects.play(VoiceSoundEffects.Effect.RING)
                delay(MIN_RING_MS)
                beginListening()
            }
        }
    }

    /** 挂断：收掉录音、播报、识别，回到空闲。 */
    fun stop() {
        val wasActive = _state.value != State.Idle
        FileLogger.i(TAG, "stop() 挂断：当前状态=${_state.value} 唤醒模式=$wakeMode")
        teardown()
        _error.value = null
        // 只有真在通话中挂断才响，会话自行回到空闲（超时/失败）时不响
        if (wasActive) soundEffects.play(VoiceSoundEffects.Effect.HANGUP)
    }

    /**
     * 静音：真把录音停掉，不然系统话筒指示器还亮着，等于骗人。
     * 取消静音时只有正在聆听才重新开；在说的时候等这一轮结束会自然恢复。
     */
    fun setMuted(on: Boolean) {
        synchronized(audioLock) {
            if (_muted.value == on) return
            _muted.value = on
            if (on) {
                pendingListen?.let { setState(it, "静音，暂停启动监听") }
                clearListening()
            } else {
                val target = _state.value
                if (target != State.Listening && target != State.WakeListening) return
                queueListening(target)
            }
        }
        // stop 会等录音线程退出，不能拿着回调也需要的 audioLock 等它。
        if (on) stopRecording()
    }

    private fun clearListening() {
        listenRequest++
        recordingGeneration++
        pendingListen = null
        ackJob?.cancel()
        ackJob = null
        listenTimeoutJob?.cancel()
        listenTimeoutJob = null
        if (_state.value != State.Speaking) {
            silenceJob?.cancel()
            silenceJob = null
        }
        releaseAsr()
        wakeSession?.release()
        wakeSession = null
        clearPreRoll()
        clearUtterance()
        clearBargeBuffer()
        synchronized(wakeAudioLock) {
            wakeAudio.clear()
            wakeAudioSamples = 0
        }
        _liveText.value = ""
    }

    /**
     * 界面上的挂断。唤醒常驻时只结束这一轮、回到待命，服务继续听唤醒词；
     * 普通通话才真正收摊（服务会跟着停）。
     */
    fun hangUp() {
        if (wakeMode && _state.value != State.Idle) {
            synchronized(audioLock) {
                ongoingTurn?.cancel()
                ongoingTurn = null
                ackJob?.cancel()
                listenTimeoutJob?.cancel()
                releaseAsr()
                clearUtterance()
                clearPreRoll()
                _liveText.value = ""
                queueListening(State.WakeListening)
            }
            playback.stop()
            _error.value = null
            soundEffects.play(VoiceSoundEffects.Effect.HANGUP)
            return
        }
        stop()
    }

    /** 统一的 state 赋值入口：只在真正变化时打一条 INFO，附触发场景，便于对照 UI 状态与会话真实状态。 */
    private fun setState(to: State, scene: String) {
        val prev = _state.value
        _state.value = to
        if (prev != to) FileLogger.i(TAG, "状态迁移：$prev→$to（$scene）")
    }

    private fun teardown(stopSpeech: Boolean = true) {
        FileLogger.i(TAG, "teardown：停录音/播报/识别（stopSpeech=$stopSpeech）")
        connectTonePlayed = false
        synchronized(audioLock) {
            startJob?.cancel()
            startJob = null
            ongoingTurn?.cancel()
            ongoingTurn = null
            silenceJob?.cancel()
            silenceJob = null
            clearListening()
            setState(State.Idle, "teardown 收尾")
            _muted.value = false
        }
        stopRecording()
        if (stopSpeech) playback.stop()
        audioSession.exitCommunicationMode()
    }

    /** 用户主动打断当前播报/思考，直接回到收音。 */
    fun interrupt() {
        if (_state.value == State.Speaking || _state.value == State.Thinking) backToListening()
    }

    /** 打断后的共同收尾：停播、废掉这一轮、回到收音。 */
    private fun backToListening() {
        turnInterrupted = true
        playback.stop()
        ongoingTurn?.cancel()
        ongoingTurn = null
        queueListening(State.Listening)
    }

    /**
     * 检测到用户开口打断播报。
     *
     * 打断的那一声往往已经是半句话，先塞进回溯缓存再切识别，
     * 否则「等一下」这类词的开头会被切掉。
     */
    private fun onBargeIn() {
        val state = _state.value
        if (state != State.Thinking && state != State.Speaking) return
        FileLogger.i(TAG, "用户开口，打断播报（状态=$state）")
        bargeIn.reset()
        val blocks = bargeBuffer.toList()
        clearBargeBuffer()
        // 只补最后三块：再往前的多半是 AI 自己的声音，补进去会把它的话也识别出来
        blocks.takeLast(3).forEach { rememberPreRoll(it) }
        backToListening()
    }

    private fun rememberBargeBuffer(samples: FloatArray) {
        bargeBuffer.addLast(samples)
        bargeSamples += samples.size
        while (bargeSamples > BARGE_BUFFER_SAMPLES && bargeBuffer.isNotEmpty()) {
            bargeSamples -= bargeBuffer.removeFirst().size
        }
    }

    private fun clearBargeBuffer() {
        bargeBuffer.clear()
        bargeSamples = 0
    }

    /** 应答音轮换：同一句连着说会显得假。 */
    private fun nextFiller(): String {
        val key = FILLER_KEYS[fillerIndex % FILLER_KEYS.size]
        fillerIndex++
        return context.getString(key)
    }

    /**
     * 每场通话只预热一次应答音。
     *
     * 提交后才开始合成的话，第一声要等一次网络往返，遮不住的正是这段延迟；
     * 提前落进缓存，用户说完立刻响。
     */
    private fun warmFillersOnce() {
        if (fillersWarmed || _muted.value) return
        fillersWarmed = true
        scope.launch {
            FILLER_KEYS.forEach { key ->
                runCatching { playback.warm(context.getString(key)) }
                    .onFailure { FileLogger.w(TAG, "应答音预热失败", it) }
            }
        }
    }

    /**
     * 手动开始一次聆听（唤醒常驻时点麦克风按钮走这里），语义等同喊了一声唤醒词。
     * 只在正听唤醒词时生效；通话模式下的点按由调用方走挂断。
     */
    fun triggerListen() = synchronized(audioLock) {
        if (_state.value != State.WakeListening) return@synchronized
        // 待命时通话界面已隐藏，手动点按可以找回取消静音按钮，不能替用户开麦。
        if (_muted.value) setState(State.Listening, "静音，手动进入通话") else onWakeDetected()
    }

    /** 整场通话只响一次「接通」音，由首次进入聆听时触发。 */
    private fun playConnectToneOnce() {
        if (connectTonePlayed) return
        connectTonePlayed = true
        soundEffects.play(VoiceSoundEffects.Effect.CONNECT)
    }

    // 在投递到主线程前就登记目标，静音、挂断或再次切换才能作废尚未执行的回调。
    private fun queueListening(target: State, acknowledge: Boolean = false) {
        synchronized(audioLock) {
            if (_state.value == State.Idle) return
            if (_muted.value) return setState(target, "静音，等待恢复监听")
            pendingListen = target
            val request = ++listenRequest
            scope.launch { beginListening(target == State.WakeListening, acknowledge, request) }
        }
    }

    private suspend fun beginListening(wake: Boolean = false, acknowledge: Boolean = false, queued: Long? = null) {
        val target = if (wake) State.WakeListening else State.Listening
        val owner = currentCoroutineContext()
        val request = synchronized(audioLock) {
            if (!owner.isActive || _state.value == State.Idle) return
            if (queued != null && queued != listenRequest) return
            if (_muted.value) {
                // 记下解除静音后要回到哪，不能卡在响铃、思考或播报态。
                setState(target, "静音，等待恢复监听")
                return
            }
            if (queued == null && pendingListen == target) return
            pendingListen = target
            queued ?: ++listenRequest
        }
        fun stale() = request != listenRequest || _muted.value || !owner.isActive
        if (!wake) warmFillersOnce()
        val model = if (wake) VoiceModels.KWS_ZH else VoiceModels.ASR_ZH
        val ready = modelManager.isReady(model) ||
            runCatching { modelManager.ensureModel(model, allowDownload = false) }.isSuccess
        synchronized(audioLock) {
            if (stale()) return
            // 同类引擎的锁由上一个 session 持有，重复进入不能再申请一次。
            if (if (wake) wakeSession != null else asrSession != null) {
                pendingListen = null
                return
            }
        }
        if (!ready) return fail(if (wake) "WAKE_MODEL_UNAVAILABLE" else "MODEL_UNAVAILABLE")
        // 引擎分配后持有互斥锁，取消不能让返回值在切回主线程时丢失。
        val dir = modelManager.modelDir(model)
        val kws = if (wake) withContext(NonCancellable) {
            wakeEngine.startSession(dir, VoiceWakeWord.KEYWORDS)
        } else null
        val asr = if (!wake) withContext(NonCancellable) { asrEngine.startSession(dir) } else null
        val failure = synchronized(audioLock) {
            if (stale()) {
                kws?.release()
                asr?.release()
                return
            }
            pendingListen = null
            if (kws == null && asr == null) {
                return@synchronized if (wake) "WAKE_INIT_FAILED" else "ASR_INIT_FAILED"
            }
            asrSession?.release()
            wakeSession?.release()
            asrSession = asr
            wakeSession = kws
            clearBargeBuffer()
            clearUtterance()
            _liveText.value = ""
            if (!recorder.isRecording) {
                val generation = ++recordingGeneration
                when (recorder.start({ onPcmChunk(it, generation) }, forCall = true)) {
                    RecordStartResult.Started -> Unit
                    RecordStartResult.NoPermission -> return@synchronized "MIC_PERMISSION"
                    RecordStartResult.Failed -> return@synchronized "RECORD_FAILED"
                }
            }
            setState(target, "录音就绪")
            playConnectToneOnce()
            if (asr != null) {
                // 唤醒词尾与指令开头都在回溯缓存里，补喂和新 PCM 必须按顺序进入同一个会话。
                preRoll.forEach {
                    asr.feed(it)
                    rememberUtterance(it)
                }
                _liveText.value = asr.text
                scheduleListenTimeout()
                scheduleSilenceProbe()
                if (acknowledge) scheduleWakeAck()
            }
            clearPreRoll()
            null
        }
        if (failure != null) fail(failure)
    }

    /** 唤醒词命中：只换识别引擎，录音不中断。 */
    private fun onWakeDetected() {
        if (_muted.value || _state.value != State.WakeListening || pendingListen != null) return
        FileLogger.i(TAG, "唤醒词命中")
        soundEffects.play(VoiceSoundEffects.Effect.WAKE)
        onWakeDetected?.invoke()
        // 注意：这里不能 release 掉 wakeSession——beginListening 会在锁里接手，
        // 顺手把 KWS session 释放掉。在这里释放会和音频回调撞车（见 audioLock 注释）。
        queueListening(State.Listening, acknowledge = true)
    }

    /** 录音线程回调：按当前状态分流——唤醒态喂 KWS，识别态喂 ASR。 */
    private fun onPcmChunk(samples: FloatArray, generation: Long) {
        synchronized(audioLock) {
            if (_muted.value || generation != recordingGeneration) return
            when (_state.value) {
            State.WakeListening -> {
                rememberPreRoll(samples)
                val wakeSnapshot = takeWakeAudioSnapshot(samples)
                if (wakeSnapshot != null) {
                    val fileName = "wake-${System.currentTimeMillis()}.wav"
                    // WAV 编码与落盘移出 audioLock 到后台 IO 线程，避免阻塞实时录音线程和 KWS 识别
                    scope.launch(Dispatchers.IO) { writeWav(wakeSnapshot, fileName) }
                }
                val hit = wakeSession?.feed(samples) ?: return
                if (hit.isNotBlank()) onWakeDetected()
            }

                State.Listening -> {
                    // 只有聆听态才喂识别；思考与播报期间的音频走下面的打断检测分支
                    val session = asrSession ?: return
                    val live = session.feed(samples)
                    rememberUtterance(samples)
                    if (_liveText.value != live) _liveText.value = live
                    // 一开口就把超时计时废掉：人已经在说话了，不该再判「没人开口」
                    if (live.isNotBlank() && listenTimeoutJob?.isActive == true) {
                        listenTimeoutJob?.cancel()
                        listenTimeoutJob = null
                    }
                    // 有人开口了，沉默计时作废，下一轮从 beginListening 重新算
                    if (live.isNotBlank() && silenceJob?.isActive == true) {
                        silenceJob?.cancel()
                        silenceJob = null
                    }
                    // 停顿满阈值（1.4s 静音）即认为一句话说完
                    if (session.isEndpoint() && live.isNotBlank()) {
                        val command = stripWakeWord(live)
                        val audio = takeUtterance()
                        if (command.isBlank()) {
                            // 只听到唤醒词本身（识别常把「小染」听成「小冉」），当噪声丢掉继续听。
                            // 回溯缓存里本来就含唤醒词，不剥掉就会被当成指令发出去。
                            _liveText.value = ""
                        } else {
                            submit(command, audio)
                        }
                    }
                }

                State.Thinking, State.Speaking -> {
                    // 出声期间照常收音，但只做打断检测，绝不喂识别
                    if (turnInterrupted) return
                    if (SystemClock.elapsedRealtime() - turnStartedAt < BARGE_IN_GRACE_MS) return
                    rememberBargeBuffer(samples)
                    if (bargeIn.feed(samples, expectEcho = playback.isSpeaking.value)) onBargeIn()
                }

                else -> return
            }
        }
    }

    private fun submit(streamedText: String, audio: FloatArray) {
        if (_state.value != State.Listening) return
        ackJob?.cancel()
        ackJob = null
        listenTimeoutJob?.cancel()
        listenTimeoutJob = null
        setState(State.Thinking, "提交文本，转思考")
        _liveText.value = ""
        // 录音不关：AI 出声时用户随时能开口打断，靠回声消除把人声和自己的播报分开
        releaseAsr()
        clearBargeBuffer()
        bargeIn.reset()
        turnInterrupted = false
        turnStartedAt = SystemClock.elapsedRealtime()
        // 先说一句应答语遮住识别与模型的首字延迟；回复一到就被它 interrupt 顶掉
        playback.enqueue(nextFiller(), interrupt = true)
        // 本轮延迟基准：提交 → 首字 → 说完，只记耗时与阶段名
        val turnStart = turnStartedAt
        ongoingTurn = scope.launch {
            // 设置里填了云端识别模型就先用它：整段音频送服务端，比端上小模型准很多；
            // 没填、没 Key、请求失败都返回 null，照旧往下走离线与流式。
            val cloudText = if (audio.isNotEmpty()) {
                cloudStt.transcribe(audio)?.let { stripWakeWord(it) }?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            // 停顿后用离线模型对整句重新识别。流式为了实时只能看左边那点上下文，
            // 准头差一截；这里的音频是完整的，能拿到更准的中文。失败就退回流式结果。
            val offlineText = if (cloudText == null && audio.isNotEmpty()) {
                // 兜底：预热还没跑完（或失败）时，这里确保一次。
                // 模型不落盘时就 recognize 永远返回 null，表现是「识别毫无变化」。
                runCatching { modelManager.ensureModel(VoiceModels.ASR_ZH_OFFLINE, allowDownload = false) }
                offlineAsrEngine
                    .recognize(modelManager.modelDir(VoiceModels.ASR_ZH_OFFLINE), audio)
                    ?.let { stripWakeWord(it) }
                    ?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val text = cloudText ?: offlineText ?: streamedText
            FileLogger.i(TAG, "提交文本：云端=${cloudText != null} 离线=${offlineText != null} 长度=${text.length} 内容=$text")
            dumpUtteranceForDebug()

            var first = true
            runCatching {
                agentTurnRunner.run(
                    AgentTurnRequest(sessionId = sessionId, text = text)
                ).collect { event ->
                    if (event is AgentEvent.AssistantText && event.content.isNotBlank()) {
                        if (first) {
                            FileLogger.i(TAG, "timing stage=first_text ms=${SystemClock.elapsedRealtime() - turnStart}")
                        }
                        playback.enqueue(event.content, interrupt = first)
                        first = false
                        setState(State.Speaking, "收到首个回复片段")
                    }
                }
            }.onFailure { FileLogger.e(TAG, "通话一轮失败", it) }

            // 本轮回复已收完：最后那句没带句末标点的补投出去，否则它一个字也不会被念。
            playback.finishUtterance()
            awaitSpeechDone()
            FileLogger.i(TAG, "timing stage=turn_done ms=${SystemClock.elapsedRealtime() - turnStart}")
            if (_state.value == State.Idle) return@launch
            beginListening(wake = wakeMode)
        }
    }

    /**
     * 把本次录到的整句音频存成 WAV，带「提交文本：…」的行一起看。
     *
     * 识别结果离谱时，光看文本分不清是「麦克风没收到人声」「收到的是环境音」
     * 还是「音频没问题但模型认错」，把原始音频留下来听一遁最直接。
     */
    private fun dumpUtteranceForDebug() {
        if (!isDebuggable()) return
        runCatching {
            val pcm = synchronized(audioLock) {
                val total = utterance.sumOf { it.size }
                if (total == 0) return@runCatching
                val all = FloatArray(total)
                var offset = 0
                utterance.forEach { block ->
                    block.copyInto(all, offset)
                    offset += block.size
                }
                all
            }
            val fileName = "utt-${System.currentTimeMillis()}.wav"
            scope.launch(Dispatchers.IO) { writeWav(pcm, fileName) }
        }.onFailure { FileLogger.w(TAG, "调试音频落盘失败", it) }
    }

    /** 项目未开启 BuildConfig，用 ApplicationInfo 的标志判断调试构建。 */
    private fun isDebuggable(): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /**
     * 唤醒监听期的音频也周期性落盘（调试构建）。
     *
     * 唤醒词不命中时，提交路径根本走不到，光靠提交时的音频无从判断「麦克风到底收到什么」。
     * 每满 [WAKE_DUMP_SECONDS] 秒存一个文件，人喊的时候必有一份落在里面。
     */
    private fun takeWakeAudioSnapshot(samples: FloatArray): FloatArray? {
        if (!isDebuggable()) return null
        synchronized(wakeAudioLock) {
            wakeAudio.add(samples)
            wakeAudioSamples += samples.size
            if (wakeAudioSamples < 16000 * wakeDumpSeconds) return null
            val all = FloatArray(wakeAudioSamples)
            var offset = 0
            wakeAudio.forEach { block ->
                block.copyInto(all, offset)
                offset += block.size
            }
            wakeAudio.clear()
            wakeAudioSamples = 0
            return all
        }
    }

    /** 把一段归一化 PCM 存成 16k 单声道 WAV，并限制 `debug-audio` 最多保留最近 20 个文件。 */
    private fun writeWav(pcm: FloatArray, name: String) {
        runCatching {
            val dir = java.io.File(context.filesDir, "debug-audio").apply { mkdirs() }
            val out = java.io.File(dir, name)
            val bytes = ByteArray(44 + pcm.size * 2)
            writeWavHeader(bytes, pcm.size)
            var i = 44
            pcm.forEach { s ->
                val v = (s.coerceIn(-1f, 1f) * 32767).toInt()
                bytes[i++] = (v and 0xFF).toByte()
                bytes[i++] = ((v shr 8) and 0xFF).toByte()
            }
            out.writeBytes(bytes)
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
            if (files != null && files.size > MAX_DEBUG_AUDIO_FILES) {
                files.sortedByDescending { it.lastModified() }
                    .drop(MAX_DEBUG_AUDIO_FILES)
                    .forEach { runCatching { it.delete() } }
            }
            FileLogger.i(TAG, "调试音频已存：${out.absolutePath} 时长=${pcm.size * 1000 / 16000}ms")
        }.onFailure { FileLogger.w(TAG, "调试音频落盘失败", it) }
    }

    private fun writeWavHeader(bytes: ByteArray, samples: Int) {
        val dataLen = samples * 2
        fun putStr(off: Int, s: String) = s.forEachIndexed { i, c -> bytes[off + i] = c.code.toByte() }
        fun putInt(off: Int, v: Int) {
            bytes[off] = (v and 0xFF).toByte()
            bytes[off + 1] = ((v shr 8) and 0xFF).toByte()
            bytes[off + 2] = ((v shr 16) and 0xFF).toByte()
            bytes[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(off: Int, v: Int) {
            bytes[off] = (v and 0xFF).toByte()
            bytes[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        putStr(0, "RIFF")
        putInt(4, 36 + dataLen)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1)
        putShort(22, 1)
        putInt(24, 16000)
        putInt(28, 32000)
        putShort(32, 2)
        putShort(34, 16)
        putStr(36, "data")
        putInt(40, dataLen)
    }

    /** 等队列播完：先等段数归零，再等最后一段真的出完声。 */
    private suspend fun awaitSpeechDone() {
        playback.pendingCount.first { it == 0 }
        playback.isSpeaking.first { !it }
    }

    /**
     * 剥掉识别结果开头的唤醒词，只留真正的指令。
     *
     * 唤醒词会跟着回溯缓存一起进识别，而本机识别对「小染」的转写并不稳定
     * （常写成「小冉」「小然」），所以按字类匹配，不按固定字符串。
     * 剥完剩空串就意味着用户只是叫了一声，由调用方丢弃。
     */
    private fun stripWakeWord(text: String): String {
        val trimmed = text.trim()
        val match = WAKE_PREFIX.find(trimmed) ?: return trimmed
        return trimmed.substring(match.range.last + 1)
            .trimStart('，', ',', '。', '.', '！', '!', '、', '：', ':', ' ')
    }

    /** 释放识别会话；必须拿锁，否则可能和正在 feed 的音频回调撞车。 */
    private fun releaseAsr() = synchronized(audioLock) {
        asrSession?.release()
        asrSession = null
    }

    /** 累计本句音频，超过上限就从头部丢掉（防止长时间无人说话时无限增长）。 */
    private fun rememberUtterance(samples: FloatArray) {
        utterance.add(samples)
        utteranceSamples += samples.size
        while (utteranceSamples > UTTERANCE_MAX_SAMPLES && utterance.size > 1) {
            utteranceSamples -= utterance.removeAt(0).size
        }
    }

    /** 取出并清空本句音频（拼成连续 PCM 交给离线模型）。 */
    private fun takeUtterance(): FloatArray {
        if (utterance.isEmpty()) return FloatArray(0)
        val out = FloatArray(utteranceSamples)
        var offset = 0
        for (block in utterance) {
            block.copyInto(out, offset)
            offset += block.size
        }
        utterance.clear()
        utteranceSamples = 0
        return out
    }

    private fun clearUtterance() {
        utterance.clear()
        utteranceSamples = 0
    }

    /** 10 秒没人开口就结束这次聆听（唤醒模式下回听唤醒词，不硬耗着）。 */
    private fun scheduleListenTimeout() {
        listenTimeoutJob?.cancel()
        if (!wakeMode) return
        listenTimeoutJob = scope.launch {
            delay(LISTEN_TIMEOUT_MS)
            if (!_muted.value && _state.value == State.Listening && _liveText.value.isBlank()) {
                FileLogger.i(TAG, "聆听超时，没听到人说话")
                stopRecording()
                releaseAsr()
                beginListening(wake = true)
            }
        }
    }

    /**
     * 好久没人说话就让 TA 问一句，再久一点就挂断。
     *
     * 唤醒常驻不参与：那边有 10 秒回待命的超时，本来就不会干耗着。
     */
    private fun scheduleSilenceProbe() {
        silenceJob?.cancel()
        if (wakeMode) return
        silenceJob = scope.launch {
            delay(SILENCE_ASK_MS)
            if (_state.value != State.Listening || _liveText.value.isNotBlank() || _muted.value) return@launch
            setState(State.Speaking, "沉默探测：问一句")
            stopRecording()
            releaseAsr()
            playback.enqueue(context.getString(R.string.voice_call_still_there), interrupt = true)
            awaitSpeechDone()
            if (_state.value == State.Idle) return@launch
            beginListening()
            // 问过还不说话，就当真没人了
            delay(SILENCE_HANG_UP_MS)
            if (_state.value == State.Listening && _liveText.value.isBlank() && !_muted.value) {
                FileLogger.i(TAG, "沉默时间过长，挂断")
                stop()
            }
        }
    }

    /** 延迟播唤醒应答语：这段时间足够「连说」出字，出字就不播了。 */
    private fun scheduleWakeAck() {
        ackJob?.cancel()
        ackJob = scope.launch {
            delay(WAKE_ACK_DELAY_MS)
            if (!_muted.value && _state.value == State.Listening && _liveText.value.isBlank()) speakWakeAck()
        }
    }

    /** 应答语「我在」：先停收音再说，免得把它自己录进去。 */
    private fun speakWakeAck() {
        if (_state.value != State.Listening) return
        setState(State.Speaking, "播唤醒应答语")
        stopRecording()
        releaseAsr()
        playback.enqueue(context.getString(R.string.voice_wake_ack), interrupt = true)
        ongoingTurn = scope.launch {
            awaitSpeechDone()
            if (_state.value == State.Idle) return@launch
            // 应答完继续收音（而不是回听唤醒词）：用户接下来那句就是指令
            beginListening()
        }
    }

    private fun rememberPreRoll(samples: FloatArray) {
        preRoll.addLast(samples)
        preRollSamples += samples.size
        while (preRollSamples > PRE_ROLL_SAMPLES && preRoll.isNotEmpty()) {
            preRollSamples -= preRoll.removeFirst().size
        }
    }

    private fun clearPreRoll() {
        preRoll.clear()
        preRollSamples = 0
    }

    private fun stopRecording() {
        if (recorder.isRecording) recorder.stop()
    }

    private fun fail(code: String) {
        FileLogger.w(TAG, "通话失败：$code")
        FileLogger.i(TAG, "fail() 入口：当前状态=${_state.value} 原因=$code")
        // 语音场景下人多半没在看屏幕，失败原因必须说出来，不能只画在界面上；
        // 所以这里不调 playback.stop()，让刚排进去的那句提示能念完。
        teardown(stopSpeech = false)
        _error.value = code
        playback.enqueue(speechForError(code), interrupt = true)
    }

    /** 把内部错误码翻成人话，并说清要开哪个权限、去哪儿开。 */
    private fun speechForError(code: String): String = when (code) {
        "MIC_PERMISSION" -> context.getString(R.string.voice_err_mic_permission)
        "MODEL_UNAVAILABLE", "WAKE_MODEL_UNAVAILABLE" -> context.getString(R.string.voice_err_model)
        "NO_WORKSPACE" -> context.getString(R.string.voice_err_no_workspace)
        "NO_SESSION" -> context.getString(R.string.voice_err_no_session)
        else -> context.getString(R.string.voice_err_audio)
    }

    private companion object {
        const val TAG = "VoiceCallSession"

        /** 唤醒前的回溯缓存：盖住「唤醒词报出」到「识别引擎启动」之间的空档，接住紧跟唤醒词的那句指令。 */
        const val PRE_ROLL_MS = 1200
        const val PRE_ROLL_SAMPLES = 16000 * PRE_ROLL_MS / 1000

        /** 拨出后至少响这么久再开始听，不然像没有人接。 */
        const val MIN_RING_MS = 1_500L

        /** 聆听超时：开了口但 10 秒没听到人说话，自动结束这次聆听。 */
        const val LISTEN_TIMEOUT_MS = 10_000L

        /** 一声不响这么久，让 TA 问一句还在不在。 */
        const val SILENCE_ASK_MS = 120_000L

        /** 问过之后再等这么久还没人说话，挂断。 */
        const val SILENCE_HANG_UP_MS = 60_000L

        /** 唤醒词的转写容错：小/晓 + 染/冉/然/燃，最多两组。 */
        val WAKE_PREFIX = Regex("^[小晓][染冉然燃][小晓]?[染冉然燃]?")

        /** 本句音频上限：30 秒（16k 单声道），超了就丢最早的块。 */
        const val UTTERANCE_MAX_SAMPLES = 16000 * 30

        /** 唤醒后等多久还没听到内容，就播应答语。 */
        const val WAKE_ACK_DELAY_MS = 1200L

        /** 提交后先留这么久，避开这句话的尾音，再允许开口打断。 */
        const val BARGE_IN_GRACE_MS = 800L

        /** 打断判定的回溯窗口：命中时把最近这段补喂给新的识别会话。 */
        const val BARGE_BUFFER_MS = 400
        const val BARGE_BUFFER_SAMPLES = 16000 * BARGE_BUFFER_MS / 1000
        const val MAX_DEBUG_AUDIO_FILES = 20

        /** 应答音候选，轮换使用。 */
        val FILLER_KEYS = intArrayOf(
            R.string.voice_call_filler_ack,
            R.string.voice_call_filler_here,
            R.string.voice_call_filler_go_on,
        )
    }
}
