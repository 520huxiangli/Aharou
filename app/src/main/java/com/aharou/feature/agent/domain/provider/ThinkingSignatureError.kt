package com.aharou.feature.agent.domain.provider

import com.aharou.core.util.UpstreamErrorBodyCarrier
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
    // 适配器在抛出前会用 enrichWithHttpErrorBody 把 HttpException 包成 EnrichedHttpException
    //（继承 IllegalStateException，原始异常挂在 cause 上），只认最外层类型会让签名 400 的
    // 自动清理在真实链路上永远不触发，因此沿 cause 链找状态码与错误体。
    val chain = generateSequence(this) { it.cause }.toList()
    val status = chain.firstNotNullOfOrNull { error ->
        when (error) {
            is HttpException -> error.code()
            is EnrichedHttpException -> error.statusCode
            else -> null
        }
    } ?: return null
    if (status != 400) return null
    // errorBody 只能读一次，enrich 阶段已消费过；优先取载体里保存的原文。
    val body = chain.firstNotNullOfOrNull { error ->
        (error as? UpstreamErrorBodyCarrier)?.upstreamErrorBody?.takeIf { it.isNotBlank() }
            ?: (error as? HttpException)?.extractRawErrorBody()
    } ?: return null
    val parsed = thinkingSignatureError(body, sourceIds) ?: return null
    return ThinkingSignatureInvalidException(
        fromMessageId = parsed.fromMessageId,
        message = parsed.message ?: "thinking 块签名校验失败（400）",
        cause = this
    )
}
