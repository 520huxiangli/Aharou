package com.aharou.feature.agent.domain.provider

import android.os.SystemClock
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.settings.domain.model.ProviderKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

data class AIResponse(
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    /**
     * 模型停止的原因。Anthropic: "end_turn" / "tool_use" / "max_tokens" / "refusal" /
     * "model_context_window_exceeded" / "pause_turn"；OpenAI: "stop" / "tool_calls" / "length"；
     * Gemini（generateContent 的 finishReason，全大写）: "STOP" / "MAX_TOKENS" / "SAFETY" 等；
     * Gemini（Interactions 的 status，小写）: "completed" / "requires_action" / "failed" /
     * "budget_exceeded"（`incomplete` 已由 [interactionStopReason] 归一为 "length"）。
     * 当值命中 [TRUNCATION_STOP_REASONS] 时表示输出因 token 上限被截断，Agent 循环应自动续写。
     */
    val stopReason: String? = null,
    /**
     * 服务端给出的停止原因说明（Anthropic `stop_details.explanation`）。
     * 拒答时正文可能为空，只有这里有可展示的理由。取不到时为 null。
     */
    val stopDetail: String? = null,
    /** 本轮模型的完整思考过程（对应 OpenAI/DeepSeek 的 reasoning_content）。非空时需回传给 API，否则 DeepSeek 思考模式会报 400。 */
    val reasoning: String? = null,
    /** Anthropic extended thinking 的加密签名（thinking block 的 signature）。多轮/工具循环须随 thinking 原样回传，否则 400。其他 provider 为 null。 */
    val signature: String? = null,
    /**
     * 本轮 provider 原生“思考 / 签名”块的原样快照（JSON 文本），下一轮需原样、原序回传：
     * - Anthropic：thinking / redacted_thinking 内容块数组（redacted 的 `data` 不可重建，合并多块会被 400）。
     * - Gemini（generateContent）：model 轮的 `parts` 数组，因为 `thoughtSignature` 是挂在任意 part
     *   （常在 functionCall part 或最后一个 part）上的元数据，只有整块原样回传才能保住推理连续性。
     * - Gemini（Interactions）：模型产出的 `steps` 数组（thought / model_output / function_call）。
     *   官方要求无状态模式下把这些 step 原样回传，thought 上的 `signature` 与 function_call 都不可重建。
     * 其他 provider 为 null。
     */
    val thinkingBlocksJson: String? = null,
    /** 本轮输入 token 数（来自 API 返回的 usage）。取不到时为 0。 */
    val inputTokens: Int = 0,
    /** 本轮输出 token 数（来自 API 返回的 usage）。取不到时为 0。 */
    val outputTokens: Int = 0,
    /** 本轮输入中命中服务端缓存的部分（OpenAI cached_tokens / Anthropic cache_read_input_tokens / Gemini cachedContentTokenCount）。取不到时为 0。 */
    val cachedInputTokens: Int = 0,
    /** 本轮写入服务端缓存的 token 数（Anthropic cache_creation_input_tokens）。按高于普通输入的单价计费，取不到时为 0。 */
    val cacheCreationTokens: Int = 0,
    /**
     * 本轮模型直接输出的图片（Gemini Nano Banana 图像模型走 Interactions 时产出）。
     * 元素带 base64 数据；工作流负责落盘并构造 UI 附件。其他 provider / 模型恒为空。
     */
    val images: List<AgentImage> = emptyList(),
    /**
     * 本轮服务端返回的 response id。目前只有 OpenAI Responses 通道提供（含 WebSocket 通道），
     * 下一轮续传时作为 `previous_response_id` 只发新增消息；其他 provider 恒为 null。
     */
    val responseId: String? = null
) {
    val isTruncated: Boolean
        get() = stopReason in TRUNCATION_STOP_REASONS

    /** 本轮因服务端策略/上下文超限而中止：正文可能残缺或为空，Agent 循环不应把它当正常完成继续。 */
    val isAborted: Boolean
        get() = stopReason in ABORT_STOP_REASONS

    companion object {
        /**
         * 输出被 token 上限截断（Anthropic / OpenAI / Gemini 三家的写法）。
         * Gemini Interactions 的 `incomplete` 由 [interactionStopReason] 归一到 `length` 后命中，
         * 不直接收录 `incomplete`——Responses API 的同名状态还涵盖 content_filter 等非截断原因。
         */
        val TRUNCATION_STOP_REASONS = setOf("max_tokens", "length", "MAX_TOKENS")

        /**
         * 需要向用户解释而非静默完成的 stop_reason。
         * 前三个是 Anthropic 的 refusal 与 OpenAI 两套接口的 content_filter（内容策略拦截）；大写那组是
         * Gemini generateContent 的 finishReason（安全拦截 / 禁止内容 / 黑名单 / 敏感信息）；最后两个是 Gemini Interactions 的 status。
         */
        val ABORT_STOP_REASONS = setOf(
            "refusal",
            "content_filter",
            "model_context_window_exceeded",
            "SAFETY",
            "PROHIBITED_CONTENT",
            "BLOCKLIST",
            "SPII",
            "failed",
            "budget_exceeded"
        )
    }
}

/**
 * 一次 Key 切换的结果：新 Key 与其在候选列表中的序号（1 起），供 adapter 改写凭据并通知 UI。
 * [newBaseUrl] 是新 Key 自己的地址（未单独配置时为提供商默认地址）；为 null 表示保持当前地址。
 * 必须跟着 Key 一起返回，否则重发时会出现「拿 B Key 的额度打 A 家的地址」。
 */
data class KeySwitchOutcome(
    val newKey: String,
    val newIndex: Int,
    val total: Int,
    val newBaseUrl: String? = null,
    val newEntry: ProviderKey? = null
)

/**
 * 所有候选 Key 都失败时抛出。文案已包含原始失败原因，交由上层原样展示。
 */
class AllKeysFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 流式补全过程中向上游推送的分块。
 * [TextDelta] 为模型新吐出的一小段文字（增量，非累积）；
 * [Final] 在本轮结束时给出完整结果（聚合后的文字 + 工具调用），供 Agent 循环驱动后续工具执行。
 * [Retrying] 在网络重试时推送，供 UI 展示"正在重试"提示。
 * [KeySwitched] 在多 Key 自动切换时推送，供 UI 提示本次请求已改用的 Key。
 */
sealed class AIStreamChunk {
    /** 请求在供应商并发上限前排到第 [requestsAhead] 位。仅用于 UI 展示排队提示，不进入上下文回放。 */
    data class RequestQueued(val requestsAhead: Int) : AIStreamChunk()
    /** 已取得供应商并发名额、请求即将发出。UI 据此撤掉排队提示。 */
    object RequestStarted : AIStreamChunk()
    data class TextDelta(val text: String) : AIStreamChunk()
    /** 模型新吐出的一小段思考过程（增量，非累积）。仅用于 UI 实时展示，不进入上下文回放。 */
    data class ReasoningDelta(val text: String) : AIStreamChunk()
    /**
     * 模型刚开始产出一次工具调用、工具名已经确定（参数还在流式传输中）。
     *
     * 写整份文件、长命令这类工具的参数很长，这段流式可能持续好几秒；期间既没有正文也没有
     * 思考增量，UI 只能显示笼统的「正在思考」。上游在工具名一出现就推一条本事件，UI 就能把
     * 状态换成具体场景（「正在编辑文件」）。不参与任何执行判定，纯粹是 UI 提示。
     */
    data class ToolCallDeclared(val name: String) : AIStreamChunk()
    /**
     * 工具参数仍在流式传输时的进度：已累积的字符数与行数。
     *
     * 长参数工具（写整份文件）光有「正在编辑文件」还不够，UI 说不出「写到多少了」。
     * 上报按 [ToolArgProgressThrottle] 的门限节流，同样不参与任何执行判定，纯粹是 UI 提示。
     */
    data class ToolCallArgumentProgress(
        val name: String,
        val argsSoFarChars: Int,
        val argsSoFarLines: Int
    ) : AIStreamChunk()
    data class Final(val response: AIResponse) : AIStreamChunk()
    /** 网络请求正在重试。仅用于 UI 实时展示，不进入上下文回放。[error] 为触发重试的错误摘要，供 UI 展示具体原因。 */
    data class Retrying(val attempt: Int, val maxRetries: Int, val error: RetryErrorInfo) : AIStreamChunk()
    /** 当前 Key 不可用，已自动切到第 [newIndex]/[total] 个 Key 并重发本次请求。仅用于 UI 提示。 */
    data class KeySwitched(val newIndex: Int, val total: Int) : AIStreamChunk()
}

/**
 * 工具参数流式进度的节流器：每次工具调用一份，跟着该调用所在的流式解析循环走。
 *
 * 门限取 Chatbox 的实测值——距上次上报已过 800ms、新增 ≥10 行、或新增 ≥1KB 才发一次，
 * 且累计值相比上次必须真的变了。
 * - 只按时间发，参数停顿时会反复报同一个数字，UI 白刷新；
 * - 只按体积发，写大文件时好几秒没有任何反馈，用户以为卡死；
 * - 任一条件满足就发，兼顾「停顿可见」与「写入可见」。
 *
 * 累进值按字符数计算（UTF-8 下 ASCII 参数一字符即一字节，中文参数会让 1KB 略微提前到达，无副作用）。
 * 行数按参数文本里的真实换行**与** JSON 转义后的字面量 `\n` 一起数：工具入参是 JSON 文本，
 * 写文件时的换行几乎都以 `\n` 两个字符出现，只数真实换行会永远得到 0 行。
 */
internal class ToolArgProgressThrottle {

    private var startedAtElapsed = -1L
    private var lastEmitElapsed = 0L
    private var lastChars = 0
    private var lastLines = 0

    /** 已扫描到的字符位置与对应行数，增量累计，避免每次上报都从头数一遍整段参数。 */
    private var scannedChars = 0
    private var lines = 0
    private var trailingBackslash = false

    /**
     * 采样一次；本次不满足门限时返回 null。
     *
     * [nowElapsed] 允许调用方传入，是为了同一循环里的多个工具调用共用一次时钟读取。
     */
    fun sample(
        name: String,
        accumulated: CharSequence,
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ): AIStreamChunk.ToolCallArgumentProgress? {
        scan(accumulated, scannedChars)
        return progress(name, nowElapsed)
    }

    fun append(name: String?, piece: String, nowElapsed: Long): AIStreamChunk.ToolCallArgumentProgress? {
        scan(piece, 0)
        // 名字晚到时前面的片段也要计入，但上报时钟仍从第一次具名采样开始。
        if (name.isNullOrEmpty()) return null
        return progress(name, nowElapsed)
    }

    private fun progress(name: String, nowElapsed: Long): AIStreamChunk.ToolCallArgumentProgress? {
        if (startedAtElapsed < 0) {
            startedAtElapsed = nowElapsed
            lastEmitElapsed = nowElapsed
        }
        val chars = scannedChars
        if (chars <= lastChars) return null
        val grewChars = chars - lastChars
        val grewLines = lines - lastLines
        val due = grewChars >= MIN_CHARS ||
            grewLines >= MIN_LINES ||
            nowElapsed - lastEmitElapsed >= MIN_INTERVAL_MS
        if (!due) return null
        lastChars = chars
        lastLines = lines
        lastEmitElapsed = nowElapsed
        return AIStreamChunk.ToolCallArgumentProgress(name, chars, lines)
    }

    private fun scan(chars: CharSequence, from: Int) {
        val end = chars.length
        if (from >= end) return
        var backslash = trailingBackslash
        for (index in from until end) {
            val c = chars[index]
            if (c == '\n' || (backslash && c == 'n')) lines++
            backslash = c == '\\'
        }
        trailingBackslash = backslash
        scannedChars += end - from
    }

    private companion object {
        const val MIN_INTERVAL_MS = 800L
        const val MIN_LINES = 10
        const val MIN_CHARS = 1024
    }
}

/** Responses / Interactions 已由累加器保存实参，进度只需按调用保留计数与换行边界。 */
internal class ToolArgProgressSampler {

    private class Slot {
        var name: String? = null
        val throttle = ToolArgProgressThrottle()
    }

    private val slots = HashMap<String, Slot>()

    fun declare(key: String, toolName: String) {
        slots.getOrPut(key) { Slot() }.name = toolName
    }

    fun append(
        key: String,
        piece: String,
        nowElapsed: Long = SystemClock.elapsedRealtime()
    ): AIStreamChunk.ToolCallArgumentProgress? {
        val slot = slots.getOrPut(key) { Slot() }
        return slot.throttle.append(slot.name, piece, nowElapsed)
    }
}

interface AIProvider {
    var apiKey: String

    /** 鉴权方式：API Key（默认）或 OAuth 登录。OAuth 时不走多 Key 轮换。 */
    var credentialMode: CredentialMode

    /**
     * OAuth 模式下取有效 access token 的入口，由装配方注入。
     * [forceRefresh] 为 true 时强制刷新（用于 401 后的重试）；换取失败必须抛异常，不得返回空串。
     */
    var oauthTokenProvider: (suspend (forceRefresh: Boolean) -> String)?

    /** OAuth 模式下每次请求需要额外带上的头（如 OpenAI 的 Chatgpt-Account-Id、Copilot 的编辑器标识）。 */
    var oauthHeaderProvider: (suspend () -> Map<String, String>)?

    /**
     * 当前使用的 Key 条目。同一个 Key 值可配多条（不同地址），轮换、排除集与地址都必须按条目走；
     * 为 null 时退回「只有 [apiKey]」的单 Key 行为。
     */
    var keyEntry: ProviderKey?

    /** 本次请求的 Key 身份：优先条目 id，未装配时退回 Key 值。 */
    fun currentKeyId(): String = keyEntry?.id ?: apiKey

    var baseUrl: String
    var useFullUrl: Boolean

    /**
     * 切到该提供商的新版端点：OpenAI 走 Responses API（`v1/responses`），
     * Gemini 走 Interactions API（`v1beta/interactions`）。Anthropic 忽略。
     */
    var useResponseApi: Boolean

    /** OpenAI Responses 走持久 WebSocket 长连接（需服务端支持 `responses_websockets` beta）。仅 OPENAI 类型生效，其余实现忽略。 */
    var useResponseWebSocket: Boolean
    var model: String

    /**
     * 当前 provider 配置 id（数据库主键），用于关联自定义模型元数据。
     * 调用前由工作流设置；为空时元数据解析回退纯自动（拉取/内置/默认）。
     */
    var providerId: String

    /**
     * 供应商并发闸门，由 [ProviderInstanceFactory] 在装配时注入；null 表示不启用（一次性旁路调用）。
     * [maxConcurrentRequests] ≤ 0 同样视为不限，两道口子都保留是为了让旁路调用不必关心限流。
     */
    var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter?

    /** 同一供应商同时在途的请求上限；0 表示不限，见 [ProviderRequestConcurrencyLimiter]。 */
    var maxConcurrentRequests: Int

    /**
     * 把一次请求包进供应商并发名额。排队时先回调 [onQueued]（前方请求数），轮到本次时回调 [onAdmitted]。
     * 名额在请求结束、抛异常、被取消三条路径上都会归还，调用方不必自己收尾。
     */
    suspend fun <T> withRequestPermit(
        onQueued: suspend (Int) -> Unit = {},
        onAdmitted: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        val limiter = requestConcurrencyLimiter ?: run {
            onAdmitted()
            return block()
        }
        return limiter.withPermit(providerId, maxConcurrentRequests, onQueued, onAdmitted, block)
    }

    /**
     * 流式请求的闸门包装：调用方只构造原始分块流，排队/开始事件由这里推进。
     * 三个 adapter 各写一遍同样的 `flow { withRequestPermit { emitAll(...) } }` 没有意义，
     * 且这段包装必须与 [withRequestPermit] 的事件顺序保持一致，放到一处才不会漏改。
     */
    fun gatedStream(chunks: Flow<AIStreamChunk>): Flow<AIStreamChunk> = flow {
        withRequestPermit(
            onQueued = { emit(AIStreamChunk.RequestQueued(it)) },
            onAdmitted = { emit(AIStreamChunk.RequestStarted) }
        ) {
            emitAll(chunks)
        }
    }

    /**
     * 当前会话 id，仅用于日志归档：调用前由工作流设置，[com.aharou.core.util.AILogger]
     * 据此把每次请求/响应写到对应会话的文件。为 null 时落到 `session-unknown.log`。
     */
    var logSessionId: String?

    /**
     * 自定义请求头（Header 名 -> 值，值可含 `{{SESSION_ID}}` / `{{API_KEY}}` 占位符）。
     * 由 [com.aharou.feature.agent.domain.provider.resolveCustomHeaders] 替换占位符后写出，
     * 完全覆盖该提供商请求的同名默认头。
     */
    var customHeaders: Map<String, String>

    /**
     * 多 Key 自动切换钩子，由工作流在装配 provider 时注入；为 null 表示不启用（如生图等旁路）。
     * 入参为本次失败异常、当前使用的 Key、本次请求已试过的 Key 集合。返回非 null 表示已切到
     * [KeySwitchOutcome.newKey]，adapter 应改写 [apiKey] 并重发；返回 null 表示不是「Key 不可用」
     * 类失败或候选已用尽（用尽时实现方抛 [AllKeysFailedException]）。
     */
    var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)?

    /**
     * 本次请求允许的最大输出 token 数，来自模型元数据的输出上限（models.dev `limit.output`）。
     * 调用前由工作流设置；为 null 时各 adapter 用自身默认值或不发该参数。
     */
    var maxOutputTokens: Int?

    /**
     * 本次请求的采样温度，调用前由工作流按模型元数据设置（见 [fixedTemperature]）。
     * null 表示请求里不带该字段、用服务端默认——服务端把温度固定住的模型（kimi-k3、gpt-5 系等）
     * 带上任何值都会 400。
     */
    var temperature: Float?

    /**
     * 流式请求等待首个内容块的上限（毫秒），调用前由工作流按「偏好设置 → 网络」写入。
     * 默认 5 分钟；0 表示不限制，此时仅靠连接超时与手动取消兜底。
     */
    var firstByteTimeoutMs: Long

    /**
     * 流式响应中相邻两个数据块之间的最大等待（毫秒），0（默认）表示不限制。
     * 非 0 时超过该间隔未收到任何数据即关闭流，触发可重试的 IOException。
     */
    var streamIdleTimeoutMs: Long

    /**
     * 网络请求（含流式）的最大重试次数，不含首次请求；调用前由工作流按「偏好设置 → 网络」写入。
     * 默认 6；0 表示失败即抛出、不重试。
     */
    var maxNetworkRetries: Int

    /**
     * 单轮补全。[tools] 会以提供商的 function-calling 格式真正发给模型，
     * 模型若决定调用工具，结果会出现在返回的 [AIResponse.toolCalls] 中。
     * [reasoningEffort] 为思考强度（"low"/"medium"/"high"），仅 OpenAI 系生效；
     * Anthropic/Gemini 与不支持该参数的模型忽略。
     * [fastMode] 为 OpenAI 系的服务档位（`service_tier: "fast"`），只有 Responses / Chat
     * Completions 两条 OpenAI 通道会写出该字段，其余 provider 无对应概念、实现里直接忽略。
     */
    suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool> = emptyList(),
        reasoningEffort: String? = null,
        fastMode: Boolean = false
    ): AIResponse

    /**
     * 流式单轮补全：以 SSE 逐字接收模型回复。文字以 [AIStreamChunk.TextDelta] 增量推送，
     * 本轮结束时以 [AIStreamChunk.Final] 给出聚合后的完整 [AIResponse]（含工具调用）。
     * 工具调用的 function-calling 语义与 [complete] 一致。
     * [reasoningEffort] / [fastMode] 同 [complete]。
     */
    fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool> = emptyList(),
        reasoningEffort: String? = null,
        fastMode: Boolean = false
    ): Flow<AIStreamChunk>

    /**
     * 释放与本次 provider 实例绑定的长连接（当前只有 OpenAI Responses WebSocket 持有）。
     * 必须由上层在会话切换 / 实例丢弃时调用，否则连接会一直挂在连接池里。
     * 默认空实现：无长连接的 adapter 无需关心。
     */
    suspend fun close() = Unit
}

private val VERSION_SEGMENT_REGEX = Regex("""^v\d+.*$""", RegexOption.IGNORE_CASE)

/** 供应商鉴权方式。 */
enum class CredentialMode { API_KEY, OAUTH }

/**
 * OAuth 凭据不可用（未登录、凭据被清、刷新被拒）。消息是给排查用的诊断文案，
 * UI 应自行根据该类型提示「需要重新登录」。
 */
class OAuthLoginRequiredException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 沿 cause 链判断是否 401（兼容 [EnrichedHttpException] 的包装）。 */
fun Throwable.isUnauthorized(): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth < 6) {
        when (current) {
            is retrofit2.HttpException -> if (current.code() == 401) return true
            is EnrichedHttpException -> if (current.statusCode == 401) return true
        }
        current = current.cause
        depth++
    }
    return false
}

/**
 * OAuth 模式下取本次请求的 access token；非 OAuth 返回 null。
 * 取不到时抛 [OAuthLoginRequiredException]，而不是拿空 Key 静默发出请求。
 */
suspend fun AIProvider.oauthAccessToken(forceRefresh: Boolean = false): String? {
    if (credentialMode != CredentialMode.OAUTH) return null
    val provider = oauthTokenProvider
        ?: throw OAuthLoginRequiredException("OAuth 凭据提供者未装配，请重新登录")
    return try {
        provider(forceRefresh)
    } catch (e: OAuthLoginRequiredException) {
        throw e
    } catch (e: Exception) {
        throw OAuthLoginRequiredException("OAuth 凭据已失效，请重新登录：${e.message ?: e.javaClass.simpleName}", e)
    }
}

/** OAuth 模式下请求附带的额外头；非 OAuth 为空。 */
suspend fun AIProvider.oauthExtraHeaders(): Map<String, String> =
    if (credentialMode != CredentialMode.OAUTH) emptyMap() else oauthHeaderProvider?.invoke().orEmpty()

/**
 * 401 时强制刷新一次 token 并重发一次，不无限循环。
 * [block] 内部必须每次重新取 token（第二次调用才能拿到刷新后的值）。
 */
suspend fun <T> AIProvider.withOAuthRefreshRetry(block: suspend () -> T): T {
    if (credentialMode != CredentialMode.OAUTH) return block()
    return try {
        block()
    } catch (e: Throwable) {
        if (!e.isUnauthorized()) throw e
        oauthAccessToken(forceRefresh = true)
        block()
    }
}

/**
 * 把提供商自定义请求头中的占位符替换为运行时值后返回最终待写出的 Header 表。
 * 目前支持 `{{SESSION_ID}}`（当前会话 id，无会话时替换为空串）与 `{{API_KEY}}`（本次实际取用的 Key）。
 * 空 Header 名在保存侧已被清洗，这里再防御性跳过一次。
 */
fun resolveCustomHeaders(
    customHeaders: Map<String, String>,
    sessionId: String?,
    apiKey: String
): Map<String, String> = customHeaders
    .filterKeys { it.isNotBlank() }
    .mapValues { (_, raw) ->
        raw.replace("{{SESSION_ID}}", sessionId ?: "")
            .replace("{{API_KEY}}", apiKey)
    }

/** 官方给出推荐采样温度、填别的值会明显掉效果的 Gemini 世代；其余 Gemini 不发温度。 */
private val GEMINI_MODELS_WITH_SAMPLING_DEFAULTS = listOf(
    Regex("""gemini-2[.-]5([.-]|$)"""),
    Regex("""gemini-3-(flash|pro)([.-]|$)"""),
    Regex("""gemini-3[.-]1([.-]|$)"""),
    Regex("""gemini-3[.-]5-flash(?!-lite)([.-]|$)""")
)

/**
 * 部分模型的采样温度被服务端钉死在某个值上（或官方明确要求用该值），这里按模型 id 给出它。
 * 表外模型返回 null，即请求不带 temperature、用服务端默认值。
 * 仅在模型元数据允许自定义温度时才取用本表：元数据说不允许的（kimi-k3、gpt-5 系等）一律不发。
 */
fun fixedTemperature(modelId: String): Float? {
    val id = modelId.lowercase()
    return when {
        id.contains("glm-4.6") || id.contains("glm-4.7") -> 1.0f
        id.contains("minimax-m2") -> 1.0f
        id.contains("gemini") ->
            if (GEMINI_MODELS_WITH_SAMPLING_DEFAULTS.any { it.containsMatchIn(id) }) 1.0f else null
        // Kimi K2 的思考型（k2-thinking / k2.5 / k2.6 …）固定 1.0，非思考的 K2 固定 0.6。
        id.contains("kimi-k2") ->
            if (listOf("thinking", "k2.", "k2p", "k2-5").any { id.contains(it) }) 1.0f else 0.6f
        else -> null
    }
}

/**
 * Builds an absolute request URL from a user-configured base URL and an API path
 * such as "v1/chat/completions". Tolerates trailing slashes and a base URL that
 * already ends with a version segment (e.g. "https://host/v1", "https://host/api/v3", "https://host/v1beta")
 * so it isn't duplicated or conflicted with "v1/".
 *
 * 边界说明（规则 2 的「base 版本优先」假设）：当 base 末尾是版本段、且待拼路径也以版本段开头时，
 * 直接丢弃路径的版本段、以 base 的版本为准。这对项目支持的全部 base 形态都是正确的——
 * 唯一 base 末尾带版本段的内置源是智谱（`https://open.bigmodel.cn/api/paas/v4`，其真实端点是
 * `.../v4/chat/completions`），此时把 OpenAI 默认路径的 `v1` 换成 base 的 `v4` 恰是所需。
 * 其余内置源（OpenAI/Anthropic/Gemini/DeepSeek 等）base 均不含版本段，走末尾拼接分支。
 * 若未来出现「base 与 path 版本段不同、且应以 path 版本为准」的源，需在此改写成
 * 相等才去重、不等则直接拼接，而不是无条件丢弃 path 版本段。
 */
/**
 * 上报一次 Key 失败并切到下一个可用 Key。返回 null 表示 [keySwitcher] 未注入、判定为非 Key 故障、
 * 或没有可切换的候选；切换成功时改写 [AIProvider.apiKey] 并把新 Key 并入 [triedKeys]。
 */
suspend fun AIProvider.switchKeyOnFailure(error: Throwable, triedKeys: MutableSet<String>): KeySwitchOutcome? {
    val switcher = keySwitcher ?: return null
    val outcome = switcher(error, currentKeyId(), triedKeys) ?: return null
    apiKey = outcome.newKey
    outcome.newEntry?.let { keyEntry = it }
    // 换 Key 同时换地址：一条 Key 走官方、一条走中转时，只换鉴权头会把请求发错家。
    outcome.newBaseUrl?.let { baseUrl = it }
    triedKeys += outcome.newEntry?.id ?: outcome.newKey
    return outcome
}

/**
 * 请求鉴权头值：空 Key（免鉴权供应商）返回 null，Retrofit 会据此**省略**对应的鉴权头。
 * 用于 [OI] 兼容与其它需要 `Authorization: Bearer` 的供应商；Anthropic/Gemini 传原始 Key 即可。
 */
fun bearerTokenOrNull(apiKey: String): String? =
    apiKey.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

fun joinUrl(baseUrl: String, path: String): String {
    val base = baseUrl.trim().trimEnd('/')
    val cleanPath = path.trimStart('/')
    
    val lastSegment = base.substringAfterLast('/', "")
    
    // 1. 如果 base 末尾与 path 开头是完全相同的 segment（如 /v1 与 v1/chat），去重
    if (lastSegment.isNotEmpty() && cleanPath.startsWith("$lastSegment/", ignoreCase = true)) {
        return "$base/${cleanPath.substring(lastSegment.length + 1)}"
    }
    
    // 2. 如果 base 末尾已经是版本号（如 /v3, /v2, /v1beta 等），且待拼路径也以版本段开头（如 v1/chat, v1/models）
    if (lastSegment.matches(VERSION_SEGMENT_REGEX)) {
        val pathFirstSegment = cleanPath.substringBefore('/')
        if (pathFirstSegment.matches(VERSION_SEGMENT_REGEX)) {
            val remainingPath = cleanPath.substringAfter('/', "")
            return if (remainingPath.isNotEmpty()) "$base/$remainingPath" else base
        }
    }
    
    return "$base/$cleanPath"
}
