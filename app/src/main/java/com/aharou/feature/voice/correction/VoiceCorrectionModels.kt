package com.aharou.feature.voice.correction

/**
 * 一次语音纠错的结论。
 *
 * 原文永远原样留在 [original]：纠错只是增强，任何一步失败都只是把原文原封不动带回去，
 * 调用方不判断「成功与否」也能安全落地——[appliedText] 在没有改动时就是原文。
 */
data class CorrectionOutcome(
    val original: String,
    val corrected: String,
    val hasChange: Boolean,
    val rejectedReason: String? = null,
    val pairs: List<CorrectionPair> = emptyList(),
    val summary: String = "",
    val modelLabel: String = "",
    val durationMs: Long = 0,
    val failureDetail: String? = null,
) {
    /** 要落地时应当写入的文本：没改动、没通过校验时就是原文。 */
    val appliedText: String get() = if (hasChange) corrected else original
}

/** 一处「听成了 A、应该是 B」的替换，逐对记录供审查与学习。 */
data class CorrectionPair(val from: String, val to: String)

/** 本地词典命中。[protected] 为真的项是「已知正确写法」，只用于告诉模型别动它。 */
data class CorrectionCandidate(
    val word: String,
    val to: String,
    val confidence: Double,
    val protected: Boolean = false,
)

/** 拒绝原因。落进历史与日志，用来回答「这次为什么没纠正」。 */
object CorrectionRejectReason {
    const val DISABLED = "disabled"
    const val EMPTY_INPUT = "empty_input"
    const val TOO_LONG = "too_long"
    const val NO_PROVIDER = "no_provider"
    const val LLM_ERROR = "llm_error"
    const val EMPTY_RESULT = "empty_result"
    const val DIFF_TOO_LARGE = "diff_too_large"
}
