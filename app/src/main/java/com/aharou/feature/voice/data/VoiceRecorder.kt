package com.aharou.feature.voice.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import androidx.core.content.ContextCompat
import com.aharou.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 启动录音的结果：区分「没权限」与「设备/参数问题」，好给不同提示。 */
internal enum class RecordStartResult { Started, NoPermission, Failed }

/**
 * 录音：16kHz / 单声道 / PCM16，转为 [-1, 1] 的 FloatArray 交给识别引擎。
 *
 * 音源选 [MediaRecorder.AudioSource.VOICE_RECOGNITION]：系统会为它启用降噪与自动增益，
 * 比默认 MIC 更适合识别（这是它的设计用途）。实时通话/回声消除场景才需要 VOICE_COMMUNICATION。
 */
@Singleton
internal class VoiceRecorder @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val stateLock = Any()

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var buffer: MutableList<Float>? = null

    /** 通话场景挂上的系统音频效果；设备不支持时为 null。 */
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    private var recording = false

    /** 本次录音的起始时刻，仅用于在 stop/cancel 里打「已录多久」的诊断日志。 */
    @Volatile
    private var startedAtMs = 0L

    /** 可选的实时回调节点：每读到一块 PCM 就回调一次（流式识别用）。 */
    @Volatile
    private var chunkListener: ((FloatArray) -> Unit)? = null

    /** 录音是否进行中；用于 UI 状态与防止重复启动。 */
    val isRecording: Boolean get() = recording

    /**
     * 开始录音。已在进行中时返回 [RecordStartResult.Failed]。
     *
     * @param onChunk 每读到一块 PCM（[-1,1] 归一化）就回调一次，用于流式识别。
     *                回调在录音线程上同步执行，实现里不要做耗时操作，也不要直接更新 UI。
     * @param forCall 通话/语音对话场景：换用 [CALL_SOURCE] 音源并挂上系统回声消除，
     *                否则一边播报一边收音时 AI 会听见自己说的话。
     */
    @SuppressLint("MissingPermission")
    fun start(onChunk: ((FloatArray) -> Unit)? = null, forCall: Boolean = false): RecordStartResult = synchronized(stateLock) {
        if (recording) return RecordStartResult.Failed
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            FileLogger.w(TAG, "缺少录音权限")
            return RecordStartResult.NoPermission
        }
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuffer <= 0) {
            FileLogger.e(TAG, "无效的录音缓冲大小：$minBuffer")
            return RecordStartResult.Failed
        }
        // 取最小值的 2 倍：留出余量吸收调度抖动，又不至于让 stop 后还要读很久残留
        val bufferBytes = minBuffer * 2
        val source = if (forCall) CALL_SOURCE else MEDIA_SOURCE
        val recorder = try {
            AudioRecord(source, SAMPLE_RATE, CHANNEL, ENCODING, bufferBytes)
        } catch (e: Exception) {
            FileLogger.e(TAG, "创建 AudioRecord 失败", e)
            return RecordStartResult.Failed
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            FileLogger.e(TAG, "AudioRecord 未初始化成功")
            recorder.release()
            return RecordStartResult.Failed
        }
        if (forCall) attachCallAudioEffects(recorder)

        // 只有调用方会回读整段录音（onChunk == null）时才累积：流式路径与通话/唤醒是常驻录音，
        // 从不读 stop() 返回值，累积只会随挂机时长无限增长直至 OOM。
        val samples = if (onChunk == null) ArrayList<Float>(SAMPLE_RATE * 8) else null
        chunkListener = onChunk
        buffer = samples
        recording = true
        record = recorder
        startedAtMs = System.currentTimeMillis()

        try {
            recorder.startRecording()
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动 AudioRecord 失败", e)
            recording = false
            chunkListener = null
            buffer = null
            record = null
            releaseAudioEffects()
            runCatching { recorder.release() }
            return RecordStartResult.Failed
        }
        worker = Thread({
            val chunk = ShortArray(bufferBytes / 2)
            try {
                while (recording) {
                    val n = recorder.read(chunk, 0, chunk.size)
                    if (n <= 0) {
                        if (n < 0) FileLogger.w(TAG, "AudioRecord.read 返回 $n")
                        continue
                    }
                    // 到顶停止累积（保留开头）：samples.size 恒等于返回长度，时长与静音判定不失真，
                    // 也避免在录音线程上做 removeAt(0) 的搬移开销。
                    samples?.let { acc ->
                        synchronized(acc) {
                            val room = MAX_ACCUMULATED_SAMPLES - acc.size
                            if (room > 0) {
                                val count = if (n < room) n else room
                                for (i in 0 until count) acc.add(chunk[i] / 32768f)
                            }
                        }
                    }
                    // 流式识别：把同一块 PCM 交给回调（拷贝一份，避免与累积缓冲共享引用）
                    onChunk?.let { listener ->
                        if (recording) {
                            val copy = FloatArray(n)
                            for (i in 0 until n) copy[i] = chunk[i] / 32768f
                            listener(copy)
                        }
                    }
                }
            } catch (e: Exception) {
                FileLogger.e(TAG, "录音线程异常", e)
            }
        }, "voice-recorder").apply { isDaemon = true; start() }
        FileLogger.i(
            TAG,
            "开始录音：监听者=${if (onChunk == null) "无" else "有"} AudioRecord状态=${recorder.state} 缓冲=${bufferBytes}字节",
        )
        return RecordStartResult.Started
    }

    /**
     * 停止录音并返回采集到的 PCM。
     *
     * @return 归一化到 [-1, 1] 的样本；太短（< [MIN_DURATION_MS]）或全程静音时返回空数组，
     *         调用方据此提示「没听清」而不是把噪声当语音发出去。
     */
    fun stop(): FloatArray = synchronized(stateLock) {
        val elapsed = System.currentTimeMillis() - startedAtMs
        val acc = buffer
        FileLogger.i(TAG, "stop() 入口：recording=$recording 缓冲=${acc?.size ?: 0} 已录=${elapsed}ms")
        if (!recording) return FloatArray(0)
        recording = false
        chunkListener = null
        val targetRecord = record
        val targetWorker = worker
        record = null
        worker = null
        buffer = null
        targetRecord?.let {
            runCatching { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() }
        }
        targetWorker?.let { runCatching { it.join(500) } }
        releaseAudioEffects()
        targetRecord?.let { runCatching { it.release() } }

        val samples = if (acc != null) synchronized(acc) { acc.toFloatArray() } else FloatArray(0)

        val durationMs = samples.size * 1000L / SAMPLE_RATE
        if (durationMs < MIN_DURATION_MS) {
            FileLogger.i(TAG, "录音过短（${durationMs}ms），忽略")
            return FloatArray(0)
        }
        if (peakAmplitude(samples) < MIN_PEAK) {
            FileLogger.i(TAG, "录音近乎静音（峰值 ${"%.4f".format(peakAmplitude(samples))}），忽略")
            return FloatArray(0)
        }
        return samples
    }

    /** 丢弃当前录音，不返回数据（权限被拒 / 用户取消时用）。 */
    fun cancel() {
        synchronized(stateLock) {
            val elapsed = System.currentTimeMillis() - startedAtMs
            FileLogger.i(TAG, "cancel() 入口：recording=$recording 缓冲=${buffer?.size ?: 0} 已录=${elapsed}ms")
            if (!recording) return
            recording = false
            chunkListener = null
            val targetRecord = record
            val targetWorker = worker
            record = null
            worker = null
            buffer = null
            targetRecord?.let {
                runCatching { if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop() }
            }
            targetWorker?.let { runCatching { it.join(300) } }
            releaseAudioEffects()
            targetRecord?.let { runCatching { it.release() } }
        }
    }

    /**
     * 通话场景挂上系统回声消除与降噪：一边播报一边收音时，不消回声的话 AI 会听见自己刚说的话。
     * 设备/驱动不一定支持，[AcousticEchoCanceler.isAvailable] 为假或 create 返回 null 就静默跳过——
     * 这时仍有 [CALL_SOURCE] 音源自带的处理兜底。
     */
    private fun attachCallAudioEffects(recorder: AudioRecord) {
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        }.onFailure { FileLogger.w(TAG, "挂载通话音频效果失败", it) }
    }

    /** 释放音频效果。必须早于/同步于 AudioRecord 的释放，否则部分设备会漏资源。 */
    private fun releaseAudioEffects() {
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        echoCanceler = null
        noiseSuppressor = null
    }

    private fun peakAmplitude(samples: FloatArray): Float {
        var peak = 0f
        for (s in samples) {
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
        }
        return peak
    }

    private companion object {
        const val TAG = "VoiceRecorder"
        const val SAMPLE_RATE = 16000
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        const val MEDIA_SOURCE = MediaRecorder.AudioSource.VOICE_RECOGNITION

        /** 通话音源：系统会为它启用回声消除/降噪/自动增益，正是外放对话需要的。 */
        const val CALL_SOURCE = MediaRecorder.AudioSource.VOICE_COMMUNICATION

        /** 短于 300ms 基本是误触，不值得送去识别。 */
        const val MIN_DURATION_MS = 300L

        /** 峰值低于此值视为静音（PCM16 满量程归一化后 0.02 约等于 -34dBFS）。 */
        const val MIN_PEAK = 0.02f

        /** 整段累积上限 30 秒，与 VoiceCallSession.UTTERANCE_MAX_SAMPLES 口径一致。 */
        const val MAX_ACCUMULATED_SAMPLES = SAMPLE_RATE * 30
    }
}
