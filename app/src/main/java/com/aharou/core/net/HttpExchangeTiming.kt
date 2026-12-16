package com.aharou.core.net

import java.util.concurrent.TimeUnit

/** 重定向和重试会复用同一个 Call，分段只描述最后一次发送，总耗时仍从 callStart 算起。 */
internal class HttpExchangeTiming {
    private var requestEnd: Long? = null
    private var uploadStart: Long? = null
    private var headersEnd: Long? = null
    private var bodyStart: Long? = null
    private var hasBodyBytes = false

    fun requestHeadersEnd(now: Long) {
        requestEnd = now
    }

    fun requestBodyStart(now: Long) {
        uploadStart = now
        requestEnd = null
    }

    fun requestBodyEnd(now: Long) {
        requestEnd = now
    }

    fun responseHeadersEnd(now: Long) {
        headersEnd = now
    }

    fun responseBodyStart(now: Long) {
        bodyStart = now
    }

    fun responseBodyEnd(byteCount: Long) {
        // OkHttp 在空正文、未读就关闭时也可能补发 responseBodyStart。
        hasBodyBytes = byteCount > 0
    }

    fun logFields(callStart: Long): String = buildString {
        fun duration(key: String, start: Long?, end: Long?) {
            if (start == null || end == null) return
            val nanos = end - start
            if (nanos >= 0) append(' ').append(key).append('=').append(TimeUnit.NANOSECONDS.toMillis(nanos))
        }
        duration("uploadMs", uploadStart, requestEnd)
        duration("headersWaitMs", requestEnd, headersEnd)
        if (hasBodyBytes) {
            duration("bodyWaitMs", headersEnd, bodyStart)
            duration("firstBodyMs", callStart, bodyStart)
        }
    }
}
