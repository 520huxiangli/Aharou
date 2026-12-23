package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aharou.feature.agent.data.remote.anthropic.AnthropicMessage
import com.aharou.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aharou.feature.agent.data.remote.anthropic.AnthropicThinkingConfig
import com.aharou.feature.agent.data.remote.anthropic.AnthropicOutputConfig
import com.aharou.feature.agent.data.remote.anthropic.AnthropicToolDefinition
import com.aharou.core.util.AILogger
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.modelToolResultText
import com.aharou.feature.settings.domain.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.aharou.feature.settings.domain.model.ProviderKey
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.defaultProviderApiPath
import com.google.gson.JsonParser
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class AnthropicAdapter @Inject constructor(
    private val api: AnthropicApi
) : AIProvider {

    override var apiKey = ""
    override var credentialMode: CredentialMode = CredentialMode.API_KEY
    override var oauthTokenProvider: (suspend (Boolean) -> String)? = null
    override var oauthHeaderProvider: (suspend () -> Map<String, String>)? = null
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://api.anthropic.com/"
    override var useFullUrl = false
    override var useResponseApi = false
    override var useResponseWebSocket = false
    override var model = "claude-3-5-sonnet-20241022"
    override var providerId = ""
    override var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter? = null
    override var maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
    override var logSessionId: String? = null
    override var firstByteTimeoutMs: Long = FIRST_BYTE_TIMEOUT_MS
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = MAX_NETWORK_RETRIES

    /** 是否启用显式缓存断点（cache_control）。默认开启；第三方兼容网关严格校验未知字段时由设置项关闭。 */
    var cacheBreakpointsEnabled: Boolean = true

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    override var maxOutputTokens: Int? = null

    // null 时请求体不带 temperature（Gson 跳过 null 字段），交由服务端默认；开启 thinking 时官方要求必须不带。
    override var temperature: Float? = null

    /**
     * 客户端仿冒时的会话 id：同一个对话会话内保持不变，不同会话不同。
     * 优先由 [logSessionId] 派生（跨 provider 实例稳定），无会话时退回实例级 UUID。
     */
    private val clientSessionId: String by lazy {
        val seed = logSessionId?.takeIf { it.isNotBlank() }
        val raw = if (seed != null) {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest("$seed\u0000$providerId".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(32)
        } else {
            java.util.UUID.randomUUID().toString().replace("-", "").take(32)
        }
        "${raw.substring(0, 8)}-${raw.substring(8, 12)}-${raw.substring(12, 16)}-${raw.substring(16, 20)}-${raw.substring(20, 32)}"
    }

    /** opencode 的会话 id 形态 `ses_<32位>`。 */
    private val openCodeSessionId: String by lazy {
        "ses_${clientSessionId.replace("-", "")}"
    }

    /**
     * 自定义头 + OAuth 必需的头。
     *
     * - Claude Code / OpenCode 预设里的会话 id 是写死的，同一账号多会话会撞；这里换成每次会话稳定值，
     *   User-Agent 与 anthropic-beta 原样保留。
     * - OAuth 登录的请求必须在 anthropic-beta 里带 `oauth-2025-04-20`，否则会按普通 API Key 请求被拒；
     *   预设已有的 beta 项全部保留，只补缺。
     */
    private fun extraHeaders(): Map<String, String> {
        var headers = resolveCustomHeaders(customHeaders, logSessionId, apiKey)
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value.orEmpty()
        val isClaudeCli = ua.startsWith("claude-cli", ignoreCase = true)
        val isOpenCode = ua.startsWith("opencode", ignoreCase = true)
        if (isClaudeCli) {
            headers = headers.mapValues { (name, value) ->
                if (name.equals("X-Claude-Code-Session-Id", ignoreCase = true)) clientSessionId else value
            }
            // 只改 User-Agent 不算「像官方客户端」：X-Stainless-* 那一整套也是指纹的一部分，缺了照样被拦。
            headers = com.aharou.feature.auth.data.ClaudeCliFingerprint.mergeInto(headers)
        }
        if (isOpenCode) {
            headers = headers.mapValues { (name, value) ->
                if (
                    name.equals("x-opencode-session-id", ignoreCase = true) ||
                    name.equals("x-session-affinity", ignoreCase = true) ||
                    name.equals("x-session-id", ignoreCase = true)
                ) {
                    openCodeSessionId
                } else {
                    value
                }
            }
        }
        if (credentialMode == CredentialMode.OAUTH) {
            headers = ensureAnthropicBeta(headers, OAUTH_BETA)
        }
        return headers
    }

    /** anthropic-beta 是逗号分隔列表；缺哪项补哪项，不覆盖预设。 */
    private fun ensureAnthropicBeta(headers: Map<String, String>, beta: String): Map<String, String> {
        val key = headers.keys.firstOrNull { it.equals("anthropic-beta", ignoreCase = true) }
        val existing = key?.let { headers[it] }.orEmpty()
        val tokens = existing.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.any { it == beta }) return headers
        val merged = (tokens + beta).joinToString(",")
        return if (key != null) headers + (key to merged) else headers + ("anthropic-beta" to merged)
    }

    /** OAuth 用 Bearer，API Key 用 x-api-key；互斥，绝不两个都发。 */
    private suspend fun authParams(): Pair<String?, String?> {
        val token = oauthAccessToken()
        return if (token != null) null to "Bearer $token" else apiKey.takeIf { it.isNotBlank() } to null
    }

    /** 每次尝试前重算：多 Key 切换会同步改写 baseUrl，捕获一次的 URL 会把新 Key 发到旧地址。 */
    private fun resolveApiUrl(): String =
        if (useFullUrl) baseUrl else joinUrl(baseUrl, defaultProviderApiPath(ProviderType.ANTHROPIC))

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        // Anthropic 没有服务档位（快速模式）概念，接口参数在此直接忽略。
        @Suppress("UNUSED_PARAMETER") fastMode: Boolean
    ): AIResponse = withRequestPermit {
        completeRequest(systemPrompt, messages, tools, reasoningEffort, fastMode)
    }

    private suspend fun completeRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        @Suppress("UNUSED_PARAMETER") fastMode: Boolean
    ): AIResponse {
        val anthropicMessages = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)

        val toolDefs = tools.takeIf { it.isNotEmpty() }?.mapIndexed { index, tool ->
            AnthropicToolDefinition(
                name = tool.name,
                description = tool.description,
                input_schema = tool.toJsonSchema(),
                // 断点预算有限（每请求最多 4 个），tools 只打最后一个。
                cache_control = if (cacheBreakpointsEnabled && index == tools.lastIndex) CACHE_BREAKPOINT else null
            )
        }

        val url = resolveApiUrl()
        val limit = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
        val (thinking, outputConfig) = buildThinkingConfig(reasoningEffort, limit)
        val request = AnthropicMessageRequest(
            model = model,
            messages = anthropicMessages,
            system = buildSystemPayload(systemPrompt),
            max_tokens = limit,
            temperature = if (thinking != null) null else temperature,
            thinking = thinking,
            output_config = outputConfig,
            tools = toolDefs,
            stream = false
        )
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", url, request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, _ -> switchKeyOnFailure(e, triedKeys) != null }
            ) {
                withOAuthRefreshRetry {
                    val (key, bearer) = authParams()
                    api.createMessage(
                        url = resolveApiUrl(),
                        apiKey = key,
                        authorization = bearer,
                        extraHeaders = extraHeaders(),
                        request = request
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            throw enriched
        }
        AILogger.logResponse(logSessionId, "Anthropic", response, seq)

        var contentText = ""
        var thinkingText = ""
        var signature: String? = null
        val toolCalls = mutableListOf<ToolCall>()
        // thinking / redacted_thinking 块按返回原序原样留存，回传时不得修改也不得重排。
        val thinkingBlocks = mutableListOf<AnthropicContentBlock>()

        for (block in response.content) {
            when (block.type) {
                "text" -> contentText += block.text ?: ""
                "thinking" -> {
                    thinkingText += block.thinking ?: ""
                    signature = block.signature ?: signature
                    thinkingBlocks.add(block)
                }
                "redacted_thinking" -> thinkingBlocks.add(block)
                "tool_use" -> {
                    val arguments = block.input?.let { mapToJson(it) } ?: JsonObject(emptyMap())
                    toolCalls.add(
                        ToolCall(
                            id = block.id ?: "",
                            name = block.name ?: "",
                            arguments = arguments
                        )
                    )
                }
            }
        }

        return sanitizeTruncatedToolCalls(AIResponse(content = contentText, toolCalls = toolCalls, stopReason = response.stop_reason, stopDetail = response.stop_details?.explanation, reasoning = thinkingText.ifEmpty { null }, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks), inputTokens = anthropicTotalInputTokens(response.usage.input_tokens, response.usage.cache_read_input_tokens, response.usage.cache_creation_input_tokens), outputTokens = response.usage.output_tokens, cachedInputTokens = response.usage.cache_read_input_tokens ?: 0, cacheCreationTokens = response.usage.cache_creation_input_tokens ?: 0))
    }

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        // 同 complete：Anthropic 无服务档位，忽略。
        @Suppress("UNUSED_PARAMETER") fastMode: Boolean
    // 必须用 channelFlow + send（而非 flow + emit）：首字节超时靠取消 attempt 作用域实现，
    // 取消信号可能落在挂起的 emit 上；flow{} 里恢复后再次 emit（如 Retrying/KeySwitched）会触发
    // Flow 异常透明性违规（IllegalStateException），channel 的 send 不受该检查约束。
    ): Flow<AIStreamChunk> = gatedStream(channelFlow {
        val anthropicMessages = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)
        val toolDefs = tools.takeIf { it.isNotEmpty() }?.mapIndexed { index, tool ->
            AnthropicToolDefinition(
                name = tool.name,
                description = tool.description,
                input_schema = tool.toJsonSchema(),
                cache_control = if (cacheBreakpointsEnabled && index == tools.lastIndex) CACHE_BREAKPOINT else null
            )
        }

        val url = resolveApiUrl()
        val limit = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
        val (thinking, outputConfig) = buildThinkingConfig(reasoningEffort, limit)
        val request = AnthropicMessageRequest(
            model = model,
            messages = anthropicMessages,
            system = buildSystemPayload(systemPrompt),
            max_tokens = limit,
            temperature = if (thinking != null) null else temperature,
            thinking = thinking,
            output_config = outputConfig,
            tools = toolDefs,
            stream = true
        )
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", url, request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "Anthropic", seq)

        // 流式请求整体可重试；重试前上层会收到 Retrying 事件并清空已展示文本。
        val triedKeys = mutableSetOf(currentKeyId())
        try {
            streamWithStaircaseRetry(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, canRetry ->
                    val outcome = switchKeyOnFailure(e, triedKeys)
                    if (outcome != null && canRetry) {
                        send(AIStreamChunk.KeySwitched(outcome.newIndex, outcome.total))
                        true
                    } else false
                },
                attemptOnce = { onContent ->
                    withFirstContentTimeout(firstByteTimeoutMs) { firstContent ->
            val textBuilder = StringBuilder()
            val budget = StreamBudget()
            // content block index -> 累积中的 tool_use（仅 tool_use 块建条目，保序）。
            val toolBlocks = LinkedHashMap<Int, ToolBlockAcc>()
            var stopReason: String? = null
            var stopDetail: String? = null
            var streamInputTokens = 0
            var streamOutputTokens = 0
            var streamCachedInputTokens = 0
            var streamCacheCreationTokens = 0
            // thinking block 的加密签名（signature_delta 事件携带），随 Final 上抛供工具循环回传。
            var signature: String? = null
            // content block index -> thinking / redacted_thinking 累积；按 index 分槽，避免一轮多个思考块被合并。
            val thinkingBlocks = LinkedHashMap<Int, ThinkingBlockAcc>()

            val body = withOAuthRefreshRetry {
                val (key, bearer) = authParams()
                firstContent.awaitBody(
                    api.streamMessage(
                        url = resolveApiUrl(),
                        apiKey = key,
                        authorization = bearer,
                        extraHeaders = extraHeaders(),
                        request = request
                    )
                )
            }

            body.use { rb ->
                firstContent.attach { rb.close() }
                val idleWatchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { firstContent.closeBody() }
                val closeHandle = coroutineContext[Job]?.invokeOnCompletion {
                    runCatching { rb.close() }
                }
                try {
                    val reader = rb.charStream().buffered()
                    val rawHead = SseRawHead()
                    // 收到 message_stop 即 break；个别中转发完 stop_reason 后直接关流，内容已完整，
                    // 按正常结束收尾。两者都没有才算真断流，抛异常交给重试与日志。
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = reader.readLine()
                        if (line == null) {
                            if (stopReason != null) break
                            throw IOException(interruptedMessage("未收到 message_stop 结束标记", rawHead.text()))
                        }
                        idleWatchdog.touch()
                        if (rawHead.noteIfOther(line)) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        sseLog.append(line)
                        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                        // 单行 SSE 解析：不同上游/模型的字段类型偶有出入，Gson 的 getAsJsonObject/getAsJsonArray
                        // 在类型不符时会直接抛 ClassCastException，asString/asInt 对非原始值抛 UnsupportedOperationException。
                        // 单行异常不应中断整条流——宽松解析，出错仅跳过该行；必须放行 CancellationException。
                        try {
                            when (obj.get("type")?.asString) {
                                "error" -> {
                                    val error = obj.get("error")
                                    val errObj = error?.takeIf { it.isJsonObject }?.asJsonObject
                                    val code = errObj?.get("type")?.takeIf { it.isJsonPrimitive }?.asString
                                    val msg = errObj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                                        ?: error?.takeIf { it.isJsonPrimitive }?.asString ?: "未知错误"
                                    throw StreamApiException(code, msg)
                                }
                                "message_start" -> {
                                    val usage = obj.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    streamInputTokens = usage?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    // 缓存命中/写入数在 message_start 的 usage 里返回；部分上游会在 message_delta 补全，见该分支的覆盖逻辑。
                                    streamCachedInputTokens = usage?.get("cache_read_input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    streamCacheCreationTokens = usage?.get("cache_creation_input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                }
                                "content_block_start" -> {
                                    val index = obj.get("index")?.asInt ?: continue
                                    val block = obj.getAsJsonObject("content_block")
                                    when (block?.get("type")?.asString) {
                                        "tool_use" -> {
                                            firstContent.receivedContent()
                                            onContent()
                                            val name = block.get("name")?.asString ?: ""
                                            toolBlocks[index] = ToolBlockAcc(
                                                id = block.get("id")?.asString ?: "",
                                                name = name
                                            )
                                            // 工具名先于参数到达：立刻告诉 UI「模型准备调什么」，
                                            // 免得参数流式期间一直停在「正在思考」
                                            if (name.isNotEmpty()) send(AIStreamChunk.ToolCallDeclared(name))
                                        }
                                        "thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "thinking").also { acc ->
                                            val initial = block.get("thinking")?.takeIf { !it.isJsonNull }?.asString ?: ""
                                            budget.add(initial)
                                            acc.thinking.append(initial)
                                            if (initial.isNotEmpty()) {
                                                firstContent.receivedContent()
                                                onContent()
                                            }
                                            acc.signature = block.get("signature")?.takeIf { !it.isJsonNull }?.asString
                                        }
                                        // redacted_thinking 的 data 在 start 事件一次性给全，没有对应 delta。
                                        "redacted_thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "redacted_thinking").also { acc ->
                                            acc.data = block.get("data")?.takeIf { !it.isJsonNull }?.asString
                                            if (!acc.data.isNullOrEmpty()) {
                                                firstContent.receivedContent()
                                                onContent()
                                            }
                                        }
                                    }
                                }
                                "content_block_delta" -> {
                                    val delta = obj.getAsJsonObject("delta") ?: continue
                                    when (delta.get("type")?.asString) {
                                        "text_delta" -> {
                                            val t = delta.get("text")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                textBuilder.append(t)
                                                firstContent.receivedContent()
                                                onContent()
                                                send(AIStreamChunk.TextDelta(t))
                                            }
                                        }
                                        "thinking_delta" -> {
                                            val t = delta.get("thinking")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                        .thinking.append(t)
                                                }
                                                // 思考内容不落库、可重试重流出，但收到即说明连接已活，取消首字节超时。
                                                firstContent.receivedContent()
                                                onContent()
                                                send(AIStreamChunk.ReasoningDelta(t))
                                            }
                                        }
                                        "signature_delta" -> {
                                            val sig = delta.get("signature")?.asString ?: ""
                                            if (sig.isNotEmpty()) {
                                                signature = sig
                                                obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                        .signature = sig
                                                }
                                            }
                                        }
                                        "input_json_delta" -> {
                                            val index = obj.get("index")?.asInt
                                            val partial = delta.get("partial_json")?.asString ?: ""
                                            budget.add(partial)
                                            // 参数增量：按块累积的同时抽样进度，门限见 ToolArgProgressThrottle。
                                            index?.let { idx ->
                                                toolBlocks[idx]?.let { block ->
                                                    block.args.append(partial)
                                                    block.progress.sample(block.name, block.args)?.let { send(it) }
                                                }
                                            }
                                        }
                                    }
                                }
                                "message_stop" -> break
                                "message_delta" -> {
                                    val delta = obj.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject
                                    delta?.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString?.let {
                                        stopReason = it
                                    }
                                    delta?.get("stop_details")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("explanation")?.takeIf { !it.isJsonNull }?.asString?.let {
                                            stopDetail = it
                                        }
                                    val usage = obj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    // 官方协议 message_delta 的 usage 只有 output_tokens，但部分上游（如 New API 中转）
                                    // 会在此携带完整 usage，且这里的 input_tokens 才是终态值、与 message_start 可能不同，
                                    // 故存在即覆盖，避免总输入少算未缓存的那部分。
                                    usage?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamInputTokens = it
                                    }
                                    usage?.get("output_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamOutputTokens = it
                                    }
                                    usage?.get("cache_read_input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamCachedInputTokens = it
                                    }
                                    usage?.get("cache_creation_input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamCacheCreationTokens = it
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: StreamApiException) {
                            throw e
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            // 该行 SSE 解析失败，跳过；不影响已累积文本与后续行。
                        }
                    }
                } finally {
                    idleWatchdog.cancel()
                    closeHandle?.dispose()
                }
            }

            val toolCalls = toolBlocks.values.map { acc ->
                ToolCall(id = acc.id, name = acc.name, arguments = parseToolArguments(acc.args.toString()))
            }
            send(AIStreamChunk.Final(sanitizeTruncatedToolCalls(AIResponse(content = textBuilder.toString(), toolCalls = toolCalls, stopReason = stopReason, stopDetail = stopDetail, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks.values.map { it.toBlock() }), inputTokens = anthropicTotalInputTokens(streamInputTokens, streamCachedInputTokens, streamCacheCreationTokens), outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens, cacheCreationTokens = streamCacheCreationTokens))))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            throw enriched
        } finally {
            // 无论成功/失败/取消，把已收到的原始 SSE 落盘（重试时会从上次中断处续写）。
            sseLog.finish()
        }
    }.flowOn(Dispatchers.IO))

    /** 流式过程中按 content block index 累积的 tool_use 状态。 */
    private class ToolBlockAcc(val id: String, val name: String) {
        val args = StringBuilder()
        val progress = ToolArgProgressThrottle()
    }

    /** 流式过程中按 content block index 累积的 thinking / redacted_thinking 状态。 */
    private class ThinkingBlockAcc(val type: String) {
        val thinking = StringBuilder()
        var signature: String? = null
        var data: String? = null

        fun toBlock(): AnthropicContentBlock = AnthropicContentBlock(
            type = type,
            thinking = if (type == "thinking") thinking.toString() else null,
            signature = signature,
            data = data
        )
    }

    /** thinking / redacted_thinking 块原样序列化为快照；无块时 null。 */
    private fun encodeThinkingBlocks(blocks: List<AnthropicContentBlock>): String? =
        blocks.takeIf { it.isNotEmpty() }?.let { gson.toJson(it) }

    /** 反序列化 [encodeThinkingBlocks] 的快照；损坏或为空时返回空列表，由调用方回退旧逻辑。 */
    private fun decodeThinkingBlocks(json: String): List<AnthropicContentBlock> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            gson.fromJson(json, Array<AnthropicContentBlock>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * 思考强度 → Anthropic thinking 配置。
     * - 新模型（4.6+/5 系，支持 adaptive）：effort 档位直传 output_config，thinking 用 adaptive+summarized；
     *   "none" 关闭思考用 disabled。
     * - 旧模型（4.5 及更早，仅 budget_tokens）：low/medium/high 映射 1024/4096/8192（须小于 max_tokens），
     *   xhigh/max 归一到 high。
     */
    private fun buildThinkingConfig(reasoningEffort: String?, limit: Int): Pair<AnthropicThinkingConfig?, AnthropicOutputConfig?> {
        if (reasoningEffort == null) return null to null
        if (supportsAdaptiveThinking()) {
            if (reasoningEffort == "none") {
                return AnthropicThinkingConfig(type = "disabled") to null
            }
            return AnthropicThinkingConfig(type = "adaptive", display = "summarized") to AnthropicOutputConfig(effort = reasoningEffort)
        }
        val budget = when (reasoningEffort) {
            "low" -> MIN_THINKING_TOKENS
            "medium" -> 4096
            "high", "xhigh", "max" -> 8192
            else -> return null to null
        }
        // 思考也计入输出上限；短输出模型留一半给正文，放不下最低思考预算时省略。
        val available = limit - minOf(CONTENT_RESERVE, limit / 2)
        if (available < MIN_THINKING_TOKENS) return null to null
        return AnthropicThinkingConfig(type = "enabled", budget_tokens = minOf(budget, available)) to null
    }

    /** 是否支持 adaptive thinking：4.6+ 及 5 系（claude-<family>-4-6/4-7/4-8 或主版本 5）。 */
    private fun supportsAdaptiveThinking(): Boolean {
        val m = Regex("claude-(?:opus|sonnet|haiku|fable|mythos)-(\\d+)(?:-(\\d+))?").find(model)
        val major = m?.groupValues?.get(1)?.toIntOrNull() ?: return false
        val minor = m?.groupValues?.get(2)?.toIntOrNull()
        return major >= 5 || (major == 4 && (minor ?: 0) >= 6)
    }

    private fun convertToAnthropicMessages(messages: List<AgentMessage>, addMessageBreakpoint: Boolean): MutableList<AnthropicMessage> {
        val result = mutableListOf<AnthropicMessage>()
        // 防御性跟踪：上一个 assistant 消息是否包含 tool_use
        var lastAssistantHadToolUse = false
        // 最后一条 user 角色消息（含 tool_result 块）在 result 中的索引，供滚动 messages 断点打点。
        var lastUserIndex: Int? = null

        for (message in messages) {
            when (message) {
                is AgentMessage.UserMessage -> {
                    result.add(AnthropicMessage(role = "user", content = message.toAnthropicUserContent()))
                    lastUserIndex = result.lastIndex
                    lastAssistantHadToolUse = false
                }
                is AgentMessage.AssistantMessage -> {
                    val contentBlocks = mutableListOf<AnthropicContentBlock>()
                    // 工具循环/多轮时须把上轮 thinking / redacted_thinking 块原样、原序回传，否则 400。
                    // 优先用原生快照（唯一能满足「不得修改」的形式）；旧数据/备份恢复只有 signature 时退回单块。
                    val snapshot = decodeThinkingBlocks(message.thinkingBlocksJson)
                    if (snapshot.isNotEmpty()) {
                        contentBlocks.addAll(snapshot)
                    } else if (message.signature.isNotEmpty()) {
                        contentBlocks.add(
                            AnthropicContentBlock(
                                type = "thinking",
                                thinking = message.reasoning,
                                signature = message.signature
                            )
                        )
                    }
                    if (message.content.isNotEmpty()) {
                        contentBlocks.add(AnthropicContentBlock(type = "text", text = message.content))
                    }

                    for (toolCall in message.toolCalls) {
                         @Suppress("UNCHECKED_CAST")
                         val inputMap = jsonElementToMap(JsonObject(toolCall.arguments)) as Map<String, Any>

                         contentBlocks.add(
                            AnthropicContentBlock(
                                type = "tool_use",
                                id = toolCall.id,
                                name = toolCall.name,
                                input = inputMap
                            )
                        )
                    }

                    lastAssistantHadToolUse = message.toolCalls.isNotEmpty()

                    if (contentBlocks.isNotEmpty()) {
                        result.add(AnthropicMessage(role = "assistant", content = contentBlocks))
                    }
                }
                is AgentMessage.ToolResultMessage -> {
                    // 防御性清理：跳过没有配对 tool_use 的孤立 tool_result
                    if (!lastAssistantHadToolUse) continue
                    // 文件类工具喂模型用精简投影文本（减少完整 diff 回传的 token），UI/持久化仍走完整 result。
                    val modelText = message.modelResult
                        ?: modelToolResultText(message.toolName, message.result)
                        ?: message.result
                    val content: Any = if (message.images.isNotEmpty()) {
                        val contentList = mutableListOf<AnthropicContentBlock>()
                        if (modelText.isNotBlank()) {
                            contentList.add(AnthropicContentBlock(type = "text", text = modelText))
                        }
                        message.images.forEach { img ->
                            contentList.add(img.toAnthropicImageBlock())
                        }
                        contentList
                    } else {
                        modelText
                    }
                    val resultBlock = AnthropicContentBlock(
                        type = "tool_result",
                        tool_use_id = message.id,
                        content = content
                    )
                    // 同一条 assistant 里的多个 tool_use，其 tool_result 必须全部放进紧随的那一条 user 消息：
                    // 官方端会把连续的 user 消息合并成一轮，但部分兼容网关不合并，会直接报
                    // "`tool_use` ids were found without `tool_result` blocks immediately after"。
                    val previous = result.lastOrNull()
                    val previousBlocks = (previous?.content as? List<*>)?.filterIsInstance<AnthropicContentBlock>()
                    if (
                        previous?.role == "user" &&
                        !previousBlocks.isNullOrEmpty() &&
                        previousBlocks.all { it.type == "tool_result" }
                    ) {
                        result[result.lastIndex] = previous.copy(content = previousBlocks + resultBlock)
                    } else {
                        result.add(AnthropicMessage(role = "user", content = listOf(resultBlock)))
                    }
                    lastUserIndex = result.lastIndex
                }
            }
        }

        // 滚动 messages 断点：打在最后一条 user 消息（含 tool_result 块）的最后一个内容块上，
        // 让多步工具循环的中间 tool_result 也能持续命中 KV Cache；
        // 总断点数严格保持在 3 个（tools 末尾 1 + system 稳定前缀 1 + 最新 user 1 <= Anthropic 4 个上限）。
        if (addMessageBreakpoint) {
            val idx = lastUserIndex
            if (idx != null) {
                val msg = result[idx]
                val newContent = when (val c = msg.content) {
                    is String -> listOf(
                        AnthropicContentBlock(type = "text", text = c, cache_control = CACHE_BREAKPOINT)
                    )
                    is List<*> -> {
                        val blocks = c.map { it as AnthropicContentBlock }
                        if (blocks.isNotEmpty()) {
                            blocks.mapIndexed { i, b ->
                                if (i == blocks.lastIndex) b.copy(cache_control = CACHE_BREAKPOINT) else b
                            }
                        } else {
                            blocks
                        }
                    }
                    else -> c
                }
                result[idx] = msg.copy(content = newContent)
            }
        }

        return result
    }

    /**
     * 显式缓存断点值：Anthropic ephemeral prompt caching。
     * 若 systemPrompt 尾部包含易变的本地时间标记，按 `\n\n[System] 当前本地时间:` 拆成两块，
     * 仅对前方稳定前缀块打 cache_control，避免跨天或尾部提醒变化使整段 system 缓存失效。
     */
    private fun buildSystemPayload(systemPrompt: String): Any? {
        if (systemPrompt.isBlank()) return null
        if (!cacheBreakpointsEnabled) return systemPrompt
        val splitIdx = systemPrompt.indexOf(SYSTEM_VOLATILE_TIME_MARKER)
        if (splitIdx > 0) {
            val stable = systemPrompt.substring(0, splitIdx)
            val volatileTail = systemPrompt.substring(splitIdx)
            return listOf(
                mapOf(
                    "type" to "text",
                    "text" to stable,
                    "cache_control" to CACHE_BREAKPOINT
                ),
                mapOf(
                    "type" to "text",
                    "text" to volatileTail
                )
            )
        }
        return listOf(
            mapOf(
                "type" to "text",
                "text" to systemPrompt,
                "cache_control" to CACHE_BREAKPOINT
            )
        )
    }

    /** Convert a Map<String, Any> (from Gson) to a JsonObject */
    private fun mapToJson(map: Map<String, Any>): JsonObject {
        val mutable = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
        for ((k, v) in map) {
            mutable[k] = when (v) {
                is String -> JsonPrimitive(v)
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    mapToJson(v as Map<String, Any>)
                }
                else -> JsonPrimitive(v.toString())
            }
        }
        return JsonObject(mutable)
    }

    /** Convert a JsonObject back to Map<String, Any> for Anthropic API */
    private fun jsonElementToMap(element: kotlinx.serialization.json.JsonElement): Any {
        return when (element) {
            is JsonObject -> element.mapValues { (_, v) -> jsonElementToMap(v) }
            is kotlinx.serialization.json.JsonArray -> element.map { jsonElementToMap(it) }
            is JsonPrimitive -> element.contentOrNull ?: ""
        }
    }

    private fun AgentMessage.UserMessage.toAnthropicUserContent(): Any {
        if (images.isEmpty()) return content

        val blocks = mutableListOf<AnthropicContentBlock>()
        if (content.isNotBlank()) {
            blocks.add(AnthropicContentBlock(type = "text", text = content))
        }
        images.forEach { image ->
            blocks.add(image.toAnthropicImageBlock())
        }
        return blocks
    }

    private fun AgentImage.toAnthropicImageBlock(): AnthropicContentBlock {
        return AnthropicContentBlock(
            type = "image",
            source = mapOf(
                "type" to "base64",
                "media_type" to mimeType,
                "data" to base64Data
            )
        )
    }

    private companion object {
        /** 显式缓存断点：Anthropic ephemeral prompt caching。 */
        val CACHE_BREAKPOINT = mapOf("type" to "ephemeral")

        /** system prompt 易变尾部时间标记：用于把稳定前缀与易变尾拆成两块，只给稳定块打缓存断点。 */
        const val SYSTEM_VOLATILE_TIME_MARKER = "\n\n[System] 当前本地时间:"

        /** 模型元数据缺输出上限时的兜底最大输出 token。 */
        const val DEFAULT_MAX_TOKENS = 16384

        const val CONTENT_RESERVE = 4096
        const val MIN_THINKING_TOKENS = 1024

        /** OAuth 登录凭据要求的 anthropic-beta 条目（Claude Code 同款）。 */
        const val OAUTH_BETA = "oauth-2025-04-20"

        val gson = com.google.gson.Gson()
    }
}
