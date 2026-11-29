package com.aharou.feature.agent.domain.provider

import retrofit2.HttpException
import java.io.IOException

/**
 * Anthropic 400：回传的历史 thinking 块签名校验失败。
 *
 * 签名会因中转改写、上下文压缩、跨 Key 切换而失效；一旦失效，重发同一份历史永远是 400，
 * 只能把历史里的签名快照清掉再发一次。
 */
class ThinkingSignatureInvalidException(
    /**
     * 报错消息在会话历史里的 id；上游把索引打码或换了文案时为 null，表示无法定位。
     * 当前调用方在拿不到精确位置时直接清整个会话。
     */
    val fromMessageId: String?,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

private val THINKING_SIGNATURE_MARKERS = listOf(
    "Invalid `signature` in `thinking` block",
    "Invalid signature in thinking block"
)

private val MESSAGE_POSITION = Regex("""messages\.(\d+)\.content\.(\d+)""")

/**
 * 从 400 响应体解析签名错误；不是签名问题时返回 null。
 *
 * 识别只看文案，位置解析失败不影响降级（[fromMessageId] 为 null 时由调用方清整个会话）。
 */
internal fun thinkingSignatureError(body: String, sourceIds: List<String>): ThinkingSignatureInvalidException? {
    if (THINKING_SIGNATURE_MARKERS.none { body.contains(it) }) return null
    val messageIndex = MESSAGE_POSITION.find(body)?.groupValues?.get(1)?.toIntOrNull()
    return ThinkingSignatureInvalidException(
        fromMessageId = messageIndex?.let { sourceIds.getOrNull(it) },
        message = "thinking 块签名校验失败（400）"
    )
}

/**
 * 判断一次 HTTP 失败是否为 thinking 签名错误。
 *
 * 注意 cause 在构造时就传进去，绝不在创建后再 `initCause`：`IOException(message, null)`
 * 会把 cause 字段置成 null（而不是默认的 this），事后 initCause 会抛
 * `IllegalStateException: Can't overwrite cause`，等于恢复路径自己先崩。
 */
internal fun Throwable.asThinkingSignatureInvalid(sourceIds: List<String> = emptyList()): ThinkingSignatureInvalidException? {
    if (this !is HttpException || code() != 400) return null
    val body = extractRawErrorBody() ?: return null
    val parsed = thinkingSignatureError(body, sourceIds) ?: return null
    return ThinkingSignatureInvalidException(
        fromMessageId = parsed.fromMessageId,
        message = parsed.message ?: "thinking 块签名校验失败（400）",
        cause = this
    )
}
