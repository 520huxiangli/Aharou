package com.aharou.feature.agent.domain.workflow

import android.os.SystemClock
import com.aharou.core.privacy.OutboundMasker
import com.aharou.feature.agent.domain.privacy.OutboundStreamRestorer
import com.aharou.feature.agent.domain.workflow.StatefulAgentWorkflow.Companion.LIVE_TAIL_CHARS

// 两路流共用会话映射，但半截占位符和发送时钟必须分开。
internal class LlmStreamBuffer(masker: OutboundMasker?, private val reasoning: Boolean) {
    private val restorer = OutboundStreamRestorer(masker)
    private val buffer = StringBuilder()
    private var pending = false
    private var lastSentAt = 0L
    val length: Int get() = buffer.length
    fun isEmpty(): Boolean = buffer.isEmpty()
    fun isNotEmpty(): Boolean = buffer.isNotEmpty()
    override fun toString(): String = buffer.toString()

    fun reset() {
        buffer.setLength(0)
        restorer.reset()
        pending = false
        lastSentAt = 0L
    }

    suspend fun append(text: String, emit: suspend (AgentEvent) -> Unit): Boolean {
        val restored = restorer.onDelta(text)
        if (restored.isEmpty()) return false
        buffer.append(restored)
        val loopStart = samplingLoopStart(buffer)
        if (loopStart >= 0) cutSamplingLoop(buffer, loopStart, reasoning, emit)
        pending = true
        val now = SystemClock.elapsedRealtime()
        if (now - lastSentAt >= DELTA_THROTTLE_MS) {
            flushPending(emit)
            lastSentAt = now
        }
        return loopStart >= 0
    }

    fun finishText() {
        val tail = restorer.flush()
        if (tail.isNotEmpty()) {
            buffer.append(tail)
            pending = true
        }
    }

    suspend fun flushPending(emit: suspend (AgentEvent) -> Unit) {
        if (!pending) return
        pending = false
        var start = (buffer.length - LIVE_TAIL_CHARS).coerceAtLeast(0)
        if (start > 0 && buffer[start].isLowSurrogate() && buffer[start - 1].isHighSurrogate()) start++
        val preview = buffer.substring(start)
        emit(if (reasoning) AgentEvent.ReasoningDelta(preview) else AgentEvent.AssistantDelta(preview))
    }

    private companion object {
        const val DELTA_THROTTLE_MS = 60L
    }
}
