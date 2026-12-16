package com.aharou.core.net

import java.util.concurrent.TimeUnit

/** 重定向和重试会复用同一个 Call，分段只描述最后一次发送，总耗时仍从 callStart 算起。 */
internal class HttpExchangeTiming {
    private var requestEnd: Long? = null
    private var uploadStart: Long? = null
    private var headersEnd: Long? = null
    private var bodyStart: Long? = null
    private var hasBodyBytes = false
    private var requestBytes: Long? = null
    private var gzipAdvertised = false

    fun requestHeadersEnd(now: Long) {
        requestEnd = now
    }

    fun requestBodyStart(now: Long) {
        uploadStart = now
        requestEnd = null
    }

    fun requestBodyEnd(now: Long, byteCount: Long) {
        requestEnd = now
        requestBytes = byteCount.takeIf { it >= 0 }
    }

    fun responseHeadersEnd(now: Long, acceptEncoding: List<String> = emptyList()) {
        headersEnd = now
        // 只有响应中的 Accept-Encoding 表示请求编码偏好，不能从响应的 Content-Encoding 推断。
        gzipAdvertised = acceptEncoding.any { header ->
            header.split(',').any encoding@{ item ->
                val match = GZIP_PREFERENCE.matchEntire(item.trim()) ?: return@encoding false
                val weight = match.groups[1]?.value ?: "1"
                weight.toDouble() > 0.0
            }
        }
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
        requestBytes?.let { append(" requestBytes=").append(it) }
        if (gzipAdvertised) append(" requestGzipAdvertised=true")
        duration("headersWaitMs", requestEnd, headersEnd)
        if (hasBodyBytes) {
            duration("bodyWaitMs", headersEnd, bodyStart)
            duration("firstBodyMs", callStart, bodyStart)
        }
    }

    private companion object {
        val GZIP_PREFERENCE = Regex("""gzip(?:\s*;\s*q\s*=\s*(1(?:\.0{0,3})?|0(?:\.[0-9]{0,3})?))?""", RegexOption.IGNORE_CASE)
    }
}
