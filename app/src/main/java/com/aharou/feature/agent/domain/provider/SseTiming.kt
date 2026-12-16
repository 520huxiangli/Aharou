package com.aharou.feature.agent.domain.provider

import com.aharou.core.util.FileLogger
import java.util.concurrent.TimeUnit
import okhttp3.ResponseBody
import retrofit2.Call

/** 以 Retrofit 交回响应体为原点，区别于 OkHttp 的 callStart 和工作流的 llm_request。 */
internal class SseTiming(private val clock: () -> Long = System::nanoTime) {
    private var readyAt = clock()
    private var requestId: String? = null
    private var firstLine: Long? = null
    private var firstData: Long? = null
    private var lastDataBeforeOutput: Long? = null
    private var firstOutput: Long? = null
    private var kind: String? = null
    private var comments = 0
    private var dataLines = 0

    suspend fun awaitBody(guard: FirstContentGuard, call: Call<ResponseBody>): ResponseBody {
        val body = guard.awaitBody(call)
        readyAt = clock()
        // 只对已经创建并返回响应的 Call 取原请求，不提前触发 Retrofit 的延迟序列化。
        requestId = runCatching { Integer.toHexString(System.identityHashCode(call.request())) }.getOrNull()
        return body
    }

    fun data(line: String, head: SseRawHead): String? {
        if (firstLine == null) firstLine = clock()
        if (head.noteIfOther(line)) {
            if (firstOutput == null && line.startsWith(':')) comments++
            return null
        }
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return null
        if (firstOutput == null && payload != "[DONE]") {
            val now = clock()
            if (firstData == null) firstData = now
            lastDataBeforeOutput = now
            dataLines++
        }
        return payload
    }

    fun output(chunk: AIStreamChunk): AIStreamChunk {
        if (firstOutput != null) return chunk
        kind = when (chunk) {
            is AIStreamChunk.TextDelta -> "text"
            is AIStreamChunk.ReasoningDelta -> "reasoning"
            is AIStreamChunk.ToolCallDeclared -> "tool"
            is AIStreamChunk.Final -> "final"
            else -> return chunk
        }
        firstOutput = clock()
        return chunk
    }

    fun fields(): String = buildString {
        requestId?.let { append(" requestId=$it") }
        fun elapsed(key: String, at: Long?) {
            if (at != null) append(" $key=").append(TimeUnit.NANOSECONDS.toMillis(at - readyAt))
        }
        elapsed("firstLineMs", firstLine)
        elapsed("firstDataMs", firstData)
        elapsed("lastDataBeforeOutputMs", lastDataBeforeOutput)
        elapsed("firstOutputMs", firstOutput)
        append(" firstKind=").append(kind ?: "none")
        append(" commentsBeforeOutput=$comments dataLinesToOutput=$dataLines")
    }
}

internal suspend fun withTimedSse(
    timeoutMs: Long,
    protocol: String,
    block: suspend (FirstContentGuard, SseTiming) -> Unit
) {
    val timing = SseTiming()
    try {
        withFirstContentTimeout(timeoutMs) { guard -> block(guard, timing) }
    } finally {
        if (!FileLogger.isSilenced()) FileLogger.i("SseTiming", "protocol=$protocol origin=bodyReady${timing.fields()}")
    }
}
