package com.aharou.feature.voice.call

/**
 * 播报期间的人声检测，用来实现「AI 说话时用户一开口就掐断」。
 *
 * 外放时麦克风必然收到自己的播报，所以「有声音」不能直接当成用户开口：
 * 每段播报刚开声的那一小段只学习不判定，拿它量出回声残留的基线；之后只有明显高过
 * 基线的连续两帧才算人声。基线本身就压不住阈值，说明这台设备的回声消除没起作用，
 * 整场关掉打断——否则 AI 会听见自己、把自己打断，比不能打断更糟。
 */
internal class BargeInDetector(
    private val voicePeak: Float = DEFAULT_VOICE_PEAK,
    private val calibrateMs: Int = DEFAULT_CALIBRATE_MS,
    private val sampleRate: Int = SAMPLE_RATE,
) {

    private var calibrationSamples = 0
    private var calibrationPeak = 0f
    private var calibrated = false
    private var hits = 0
    private var lastExpectEcho = false

    /** 回声消不掉，整场禁用；只有新建实例才能恢复。 */
    var disabled = false
        private set

    /** 每轮对话开始前清计数；[disabled] 是整场结论，不在这里复位。 */
    fun reset() {
        calibrationSamples = 0
        calibrationPeak = 0f
        calibrated = false
        hits = 0
        lastExpectEcho = false
    }

    /**
     * 喂一块 PCM，返回是否判定用户开口。
     *
     * @param expectEcho 这块音频采集时扬声器正在出声。没出声就不存在自激，按绝对阈值判即可。
     */
    fun feed(samples: FloatArray, expectEcho: Boolean): Boolean {
        if (disabled || samples.isEmpty()) return false
        // 每段播报的嗓门不一样，开声时重新量一次基线；不重学的话，后一段比前一段响
        // 就会被当成用户开口，AI 自己把自己打断
        if (expectEcho && !lastExpectEcho) {
            calibrationSamples = 0
            calibrationPeak = 0f
            calibrated = false
            hits = 0
        }
        lastExpectEcho = expectEcho
        val peak = peakOf(samples)
        if (!expectEcho) {
            hits = if (peak >= voicePeak) hits + 1 else 0
            return hits >= HIT_FRAMES
        }
        if (!calibrated) {
            calibrationPeak = maxOf(calibrationPeak, peak)
            calibrationSamples += samples.size
            if (calibrationSamples >= sampleRate * calibrateMs / 1000) {
                calibrated = true
                // 残留响到这个程度，说明麦克风根本没收干净自己的声音
                if (calibrationPeak >= DISABLE_PEAK) {
                    disabled = true
                    return false
                }
            }
            return false
        }
        val gate = maxOf(voicePeak, calibrationPeak * ECHO_MARGIN)
        hits = if (peak >= gate) hits + 1 else 0
        return hits >= HIT_FRAMES
    }

    private fun peakOf(samples: FloatArray): Float {
        var peak = 0f
        for (s in samples) {
            val a = if (s < 0f) -s else s
            if (a > peak) peak = a
        }
        return peak
    }

    private companion object {
        const val SAMPLE_RATE = 16000

        /** 正常说话峰值远高于此（约 -24dBFS）；底噪与消不掉的回声残留一般低于它。 */
        const val DEFAULT_VOICE_PEAK = 0.06f

        /** 开声后先量这么久，拿它当回声残留的基线。 */
        const val DEFAULT_CALIBRATE_MS = 250

        /** 判定阈值取基线两倍，留出播报本身音量起伏的空间。 */
        const val ECHO_MARGIN = 2.0f

        /**
         * 回声残留高到这个程度就不是「消得不够干净」，而是根本没消：约 -14dBFS，
         * 只有外放声音几乎原样进了麦克风才会这样。再高地抬门限也没法区分人声，只能整场关掉。
         */
        const val DISABLE_PEAK = 0.2f

        /** 连续两帧超阈值才算，挡住单块爆音。 */
        const val HIT_FRAMES = 2
    }
}
