package com.aharou.feature.voice.correction

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.OneShotProviderFactory
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

/**
 * 语音识别结果的文本级纠错。
 *
 * 只碰文字：音频与识别链路一概不动，[correct] 拿到的是 ASR 已经给出的文本，返回的是
 * 「建议文本 + 逐对 diff」，是否落地由调用方决定（[refinedText] 是自动落地的那条路）。
 *
 * 三条硬约束：
 *  - 用 App 内已配置的 provider，不引第三方服务、不上传音频；
 *  - 任何一步失败（没配 provider、超时、模型胡说、改动过大）都返回原文并写明原因，
 *    调用方不判断也能安全使用；
 *  - 默认关闭（[VoiceCorrectionSettings]），关闭时一次模型请求都不发。
 */
@Singleton
class VoiceCorrectionEngine @Inject constructor(
    private val oneShotProviderFactory: OneShotProviderFactory,
    private val dictionary: VoiceCorrectionDictionary,
    private val settings: VoiceCorrectionSettings,
    private val history: VoiceCorrectionHistory,
) {

    /**
     * 跑一次纠错。永不抛异常（取消除外），失败时 [CorrectionOutcome.original] 就是原文。
     */
    suspend fun correct(transcript: String, source: String = SOURCE_VOICE_INPUT): CorrectionOutcome {
        val startedAt = System.currentTimeMillis()
        val outcome = try {
            doCorrect(transcript, startedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "纠错异常，返回原文：${e.javaClass.simpleName}", e)
            reject(transcript, CorrectionRejectReason.LLM_ERROR, startedAt, failureDetail = e.message)
        }
        audit(outcome, source)
        return outcome
    }

    /** 开关关着时返回 null，让调用方连「有没有改动」都不用判断。 */
    suspend fun correctIfEnabled(transcript: String, source: String = SOURCE_VOICE_INPUT): CorrectionOutcome? {
        if (!settings.isEnabled()) return null
        return correct(transcript, source)
    }

    /** 要立刻写进输入框的文本：没开自动替换、没有改动或校验没过时，原样返回。 */
    suspend fun refinedText(transcript: String, source: String = SOURCE_VOICE_INPUT): String {
        if (!settings.isEnabled() || !settings.isAutoApply()) return transcript
        return correct(transcript, source).appliedText
    }

    /** 用户采纳了这次纠错：把替换对记进本地词典。 */
    suspend fun accept(outcome: CorrectionOutcome) {
        if (!outcome.hasChange) return
        try {
            dictionary.learnFromAccepted(outcome)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "采纳纠错写入词典失败", e)
        }
    }

    /**
     * 用户在输入框里手动改过识别文本：从改动里学听错对。
     *
     * 由调用方在「编辑后失焦 / 发送」时调用即可；没开学习就什么都不做。
     */
    suspend fun captureUserEdit(before: String, after: String): List<CorrectionPair> {
        if (before == after) return emptyList()
        if (!settings.isLearning()) return emptyList()
        return try {
            dictionary.learnFromEdit(before, after)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "学习编辑内容失败", e)
            emptyList()
        }
    }

    /** 记下用户自己打的字，攒常用词（纯本地）。 */
    suspend fun noteUserText(text: String) {
        if (text.isBlank() || !settings.isLearning()) return
        try {
            dictionary.recordUserText(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "记录常用词失败", e)
        }
    }

    /** 供设置页「清除收集数据」使用。 */
    suspend fun clearLearnedData() {
        runCatching { dictionary.clear() }
        runCatching { history.clear() }
    }

    // ---- 内部 ----

    private suspend fun doCorrect(transcript: String, startedAt: Long): CorrectionOutcome {
        val text = transcript.trim()
        if (text.isEmpty()) return reject(transcript, CorrectionRejectReason.EMPTY_INPUT, startedAt)
        if (!settings.isEnabled()) return reject(transcript, CorrectionRejectReason.DISABLED, startedAt)
        if (text.length > MAX_INPUT_CHARS) return reject(transcript, CorrectionRejectReason.TOO_LONG, startedAt)

        val candidates = runCatching { dictionary.candidates(text) }
            .onFailure { FileLogger.w(TAG, "本地词典检索失败，按无候选继续", it) }
            .getOrDefault(emptyList())

        val provider = try {
            oneShotProviderFactory.create(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "取 provider 失败：${e.javaClass.simpleName}")
            null
        } ?: return reject(transcript, CorrectionRejectReason.NO_PROVIDER, startedAt)

        val raw = try {
            withTimeout(BUDGET_MS) {
                provider.complete(
                    systemPrompt = SYSTEM_PROMPT,
                    messages = listOf(AgentMessage.UserMessage(content = buildPrompt(text, candidates))),
                    tools = emptyList(),
                ).content
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "纠错调用失败，返回原文：${e.javaClass.simpleName}")
            return reject(transcript, CorrectionRejectReason.LLM_ERROR, startedAt, failureDetail = e.message)
        }

        val model = provider.model
        val corrected = cleanResult(raw)
        if (corrected.isEmpty()) {
            return reject(transcript, CorrectionRejectReason.EMPTY_RESULT, startedAt, modelLabel = model)
        }
        if (corrected == text) {
            // 模型看过但认为不用改：不算失败，也没有改动。
            return CorrectionOutcome(
                original = transcript,
                corrected = transcript,
                hasChange = false,
                modelLabel = model,
                durationMs = System.currentTimeMillis() - startedAt,
            )
        }
        if (VoiceCorrectionDiff.changeRatio(text, corrected) > MAX_CHANGE_RATIO) {
            FileLogger.i(TAG, "纠错被拒：改动过大（${text.length}→${corrected.length} 字）")
            return reject(transcript, CorrectionRejectReason.DIFF_TOO_LARGE, startedAt, modelLabel = model)
        }

        val pairs = VoiceCorrectionDiff.pairs(text, corrected)
        return CorrectionOutcome(
            original = transcript,
            corrected = corrected,
            hasChange = true,
            pairs = pairs,
            summary = VoiceCorrectionDiff.summary(pairs),
            modelLabel = model,
            durationMs = System.currentTimeMillis() - startedAt,
        )
    }

    private fun reject(
        transcript: String,
        reason: String,
        startedAt: Long,
        modelLabel: String = "",
        failureDetail: String? = null,
    ): CorrectionOutcome = CorrectionOutcome(
        original = transcript,
        corrected = transcript,
        hasChange = false,
        rejectedReason = reason,
        modelLabel = modelLabel,
        durationMs = System.currentTimeMillis() - startedAt,
        failureDetail = failureDetail,
    )

    /** 审查用：原文、结果、逐对 diff 与拒绝原因都留一份；写失败只记日志。 */
    private suspend fun audit(outcome: CorrectionOutcome, source: String) {
        if (outcome.rejectedReason == CorrectionRejectReason.DISABLED) return
        try {
            history.append(CorrectionRecord.of(outcome, source))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "纠错历史记录失败（不影响语音输入）", e)
        }
    }

    private fun buildPrompt(text: String, candidates: List<CorrectionCandidate>): String = buildString {
        val mistakes = candidates.filterNot { it.protected }
        val words = candidates.filter { it.protected }
        if (mistakes.isNotEmpty()) {
            append("可能听错的词（听错→正确）：\n")
            mistakes.forEach { append("- ").append(it.word).append(" → ").append(it.to).append('\n') }
            append('\n')
        }
        if (words.isNotEmpty()) {
            append("用户常用词（这些写法是对的，保持原样）：\n")
            words.forEach { append("- ").append(it.word).append('\n') }
            append('\n')
        }
        append("原始识别文本：\n").append(text)
    }

    /** 模型有时会裹代码块、加引号或复述一遍说明；这里只取正文一行。 */
    private fun cleanResult(raw: String): String {
        var text = raw.trim()
        val fenced = FENCE.find(text)
        if (fenced != null) text = fenced.groupValues[1]
        text = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        text = text.removePrefix("修正后：").removePrefix("修正后:")
            .removePrefix("修正结果：").removePrefix("输出：").removePrefix("输出:")
        return text.trim().trim('"', '\'', '“', '”', '「', '」', '『', '』').trim()
    }

    private companion object {
        const val TAG = "VoiceCorrection"
        const val SOURCE_VOICE_INPUT = "voice_input"

        /** 超过这个长度就不纠了：提示词太长、收益也低。 */
        const val MAX_INPUT_CHARS = 1200

        /** 单次调用的上限。纠错不挡住语音输入，所以给得宽，够慢机器慢供应商跑完。 */
        const val BUDGET_MS = 15_000L

        /** 改动超过一半视为重写，不采纳。 */
        const val MAX_CHANGE_RATIO = 0.5

        val FENCE = Regex("```[a-zA-Z0-9]*\\s*\\n?([\\s\\S]*?)```")

        /**
         * 提示词先放在代码里：`assets/prompts/` 属于提示词资产的管辖范围，这次不动。
         * 后续要收进提示词目录时，把这段常量搬到 `prompts/` 并由 PromptFileResolver 读取即可。
         */
        val SYSTEM_PROMPT = """
            你是一个语音识别的文本校对器。用户刚用语音输入了一段话，识别可能把同音字、人名、专有名词或英文术语听错。
            只做最小修正：把明显听错的词改成正确写法；不改写句子、不增删信息、不调整语气、不补充标点。
            用户常用词里的写法是用户自己的写法，必须原样保留。
            只输出修正后的完整文本，一行，不要解释，不要加引号，不要用 Markdown 代码块。
        """.trimIndent()
    }
}
