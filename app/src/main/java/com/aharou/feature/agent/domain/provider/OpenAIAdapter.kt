package com.aharou.feature.agent.domain.provider

import com.aharou.core.util.AILogger
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.settings.domain.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.aharou.feature.settings.domain.model.ProviderKey
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.defaultProviderApiPath
import java.io.IOException
import com.aharou.feature.agent.data.remote.openai.ChatCompletionRequest
import com.aharou.feature.agent.data.remote.openai.ThinkingConfig
import com.aharou.feature.agent.data.remote.openai.OpenAIChatMessage
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.modelToolResultText
import com.google.gson.JsonParser
import javax.inject.Inject
import okhttp3.OkHttpClient
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonObject
import com.aharou.feature.agent.data.remote.openai.ResponsesEvent
import com.aharou.feature.agent.data.remote.openai.ResponsesItem
import com.aharou.feature.agent.data.remote.openai.OpenAIToolCall
import com.aharou.feature.agent.data.remote.openai.OpenAIToolDefinition
import com.aharou.feature.agent.data.remote.openai.OpenAIFunctionDefinition
import com.aharou.feature.agent.data.remote.openai.OpenAIImagePart
import com.aharou.feature.agent.data.remote.openai.StreamOptions

class OpenAIAdapter @Inject constructor(
    private val api: OpenAIApi,
    internal val okHttpClient: OkHttpClient
) : AIProvider {
    /** 旁路一次性调用（生图 / 记忆整理等）不经 Hilt 装配，也不开 WebSocket，用一个共享客户端即可。 */
    constructor(api: OpenAIApi) : this(api, fallbackHttpClient)

    override var apiKey = ""
    override var credentialMode: CredentialMode = CredentialMode.API_KEY
    override var oauthTokenProvider: (suspend (Boolean) -> String)? = null
    override var oauthHeaderProvider: (suspend () -> Map<String, String>)? = null
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://api.openai.com/"
    override var useFullUrl = false
    override var useResponseApi = false

    /** Responses WebSocket 通道（默认关闭，需服务端支持 `responses_websockets` beta），实现见 ResponsesWebSocketStream.kt。 */
    internal val responsesWebSocket = ResponsesWebSocketState()

    override var useResponseWebSocket: Boolean
        get() = responsesWebSocket.enabled
        set(value) { responsesWebSocket.enabled = value }

    override var model = "gpt-4-turbo"
    override var providerId = ""
    override var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter? = null
    override var maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
    override var logSessionId: String? = null
    override var firstByteTimeoutMs: Long = FIRST_BYTE_TIMEOUT_MS
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = MAX_NETWORK_RETRIES

    /**
     * 是否在 Chat Completion 路径发送 `prompt_cache_key`（缓存 shard 路由）。
     * 默认关闭——OpenAI 官方 Chat Completion 不接受未知字段（400）；仅第三方兼容服务（DeepInfra/Cerebras 等）支持。
     * Responses API 路径官方原生支持，无条件发送，不受本开关影响。
     */
    var chatCacheKeyEnabled: Boolean = false

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    /** Codex 标识用的安装 / 会话 id：进程内保持稳定，避免每次请求都换新的。 */
    private val codexInstallationId: String by lazy { java.util.UUID.randomUUID().toString() }
    private val codexSessionId: String by lazy { java.util.UUID.randomUUID().toString() }

    /** 每次请求换一个 turn id；header 与请求体里的 codex 痕迹必须一致，因此提出来存。 */
    @Volatile
    private var codexTurnId: String = java.util.UUID.randomUUID().toString()

    // OpenAI 系不发输出上限参数（用服务端默认），仅为接口完整性保留。
    override var maxOutputTokens: Int? = null

    // null 时请求体不带 temperature（Gson 跳过 null 字段），交由服务端默认。
    override var temperature: Float? = null

    override suspend fun close() = responsesWebSocket.reset()

    internal fun extraHeaders(): Map<String, String> {
        val base = resolveCustomHeaders(customHeaders, logSessionId, apiKey)
        if (!isCodexClient()) return base
        return base + CodexClientHeaders.headers(codexSessionId, codexTurnId, model)
    }

    /**
     * 自定义头里声明了 codex 系 `originator`（`codex_exec` / `codex_cli_rs` 等）就当作
     * 用户在冒充 Codex 客户端；否则一律不发任何 codex 痕迹。
     */
    private fun isCodexClient(): Boolean = customHeaders.entries.any {
        it.key.equals("originator", ignoreCase = true) &&
            it.value.lowercase().startsWith("codex")
    }

    /**
     * 目标端点：Responses API 开启时用 `v1/responses`，否则用 chat/completions 路径（[defaultProviderApiPath]）。
     * useResponseApi 时请求体是 Responses 格式（`input`），若仍打到 chat/completions 会被服务端以
     * 「missing field `messages`」拒绝，故必须同步切端点。useFullUrl 时直接用用户填的完整 baseUrl。
     */
    internal fun resolveApiUrl(): String {
        if (useFullUrl) return baseUrl
        val path = if (useResponseApi) "v1/responses" else defaultProviderApiPath(ProviderType.OPENAI)
        return joinUrl(baseUrl, path)
    }

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ): AIResponse = withRequestPermit { completeRequest(systemPrompt, messages, tools, reasoningEffort, fastMode) }

    private suspend fun completeRequest(systemPrompt: String, messages: List<AgentMessage>, tools: List<AgentTool>, reasoningEffort: String?, fastMode: Boolean): AIResponse {
        if (useResponseApi) return completeViaResponses(systemPrompt, messages, tools, reasoningEffort, fastMode)

        val openAIMessages = buildList {
            if (systemPrompt.isNotBlank()) {
                add(OpenAIChatMessage(role = systemRoleForModel(), content = systemPrompt))
            }
            addAll(convertToOpenAIMessages(messages))
        }

        val toolDefs = tools.takeIf { it.isNotEmpty() }?.map { tool ->
            OpenAIToolDefinition(
                function = OpenAIFunctionDefinition(
                    name = tool.name,
                    description = tool.description,
                    parameters = tool.toJsonSchema()
                )
            )
        }

        val url = resolveApiUrl()
        val request = ChatCompletionRequest(
            model = model,
            messages = openAIMessages,
            temperature = temperature,
            reasoning_effort = normalizeReasoningEffort(reasoningEffort),
            tools = toolDefs,
            tool_choice = if (toolDefs != null) "auto" else null,
            stream = false,
            prompt_cache_key = if (chatCacheKeyEnabled) logSessionId else null,
            // 服务档位：非官方端点会忽略该字段，故只在用户开启快速模式时发。
            service_tier = "fast".takeIf { fastMode }
        ).withThinkingDisabled(reasoningEffort)
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", url, request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, _ -> switchKeyOnFailure(e, triedKeys) != null }
            ) {
                withOAuthRefreshRetry {
                    api.createChatCompletion(
                        url = resolveApiUrl(),
                        authorization = openAIAuthorizationHeader(),
                        extraHeaders = openAIRequestHeaders(extraHeaders()),
                        request = request
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            throw enriched
        }
        AILogger.logResponse(logSessionId, "OpenAI", response, seq)

        val message = response.choices.firstOrNull()?.message
        val finishReason = response.choices.firstOrNull()?.finish_reason
        val content = message?.content.asTextContent()
        val images = message?.images?.mapNotNull { it.toAgentImage() } ?: emptyList()
        val toolCalls = message?.tool_calls?.map { convertToToolCall(it) } ?: emptyList()
        val reasoning = message?.reasoning_content?.takeIf { it.isNotEmpty() }
            ?: message?.reasoning?.takeIf { it.isNotEmpty() }
        val usage = response.usage
        val cachedInputTokens = usage?.prompt_tokens_details?.cached_tokens ?: usage?.prompt_cache_hit_tokens ?: 0
        val cacheCreationTokens = usage?.prompt_tokens_details?.cache_write_tokens ?: 0

        return sanitizeTruncatedToolCalls(AIResponse(content = content, toolCalls = toolCalls, stopReason = finishReason, reasoning = reasoning, inputTokens = usage?.prompt_tokens ?: 0, outputTokens = usage?.completion_tokens ?: 0, cachedInputTokens = cachedInputTokens, cacheCreationTokens = cacheCreationTokens, images = images))
    }

    /**
     * o 系列推理模型不接受 system role，要求改用 developer。
     * 按前缀判定：o1/o3/o4 及后续 o 系列（o5、o6…），以及 gpt-5 系（官方归入同一「推理模型」角色约定），
     * 一律用 developer。gpt-4 及更早、以及第三方兼容服务（deepseek/kimi/minimax/moonshot 等）不命中
     * 前缀，继续走 system，不受影响。
     */
    internal fun systemRoleForModel(): String = when {
        model.startsWith("o", ignoreCase = true) -> "developer"
        model.startsWith("gpt-5", ignoreCase = true) -> "developer"
        else -> "system"
    }

    /**
     * 思考强度 → OpenAI reasoning_effort。
     * OpenAI 官方 Chat Completions 的 reasoning_effort 仅接受 low/medium/high（gpt-5 系额外支持 none，
     * 但 o 系列不接受），"none" 原样透传会在多数推理模型上 400。
     * 这里把 "none" 明确跳过（不发该字段，交由服务端默认），"xhigh"/"max" 归一到 high
     * （OpenAI 无更高档），low/medium/high 原样透传。与 Anthropic/Gemini 对齐「不可表达即跳过」的策略。
     */
    private fun normalizeReasoningEffort(effort: String?): String? = when (effort) {
        null -> null
        "none" -> null
        "xhigh", "max" -> "high"
        else -> effort
    }

    /** 各兼容渠道表达「关闭思考」的字段形态。 */
    private enum class ThinkingOffField { THINKING_DISABLED, ENABLE_THINKING_FALSE }

    /**
     * 「不思考」在 OpenAI 兼容渠道没有统一表达：[normalizeReasoningEffort] 对 none 只是「不发字段」，
     * 服务端随即回退自家默认（多数兼容渠道默认开思考），等于关不掉。
     *
     * 判定只看 baseUrl 域名：providerId 是建提供商时生成的时间戳/UUID、name 用户可随意改，都识别不出厂商。
     * 域名认不出（中转站、自建网关）一律不发——未知字段会被服务端 400，比关不掉更糟。
     */
    private fun thinkingOffField(): ThinkingOffField? {
        val url = baseUrl.lowercase()
        return when {
            // DeepSeek / Kimi / 智谱 GLM / MiniMax 的 OpenAI 兼容端点接受 Anthropic 式 thinking 开关。
            listOf(
                "api.deepseek.com",
                "api.moonshot.cn", "api.moonshot.ai",
                "open.bigmodel.cn", "api.z.ai",
                "api.minimax.io", "api.minimaxi.com", "api.minimax.chat"
            ).any { host -> url.contains(host) } -> ThinkingOffField.THINKING_DISABLED
            // 阿里 Qwen / DashScope 兼容模式用独立布尔开关。
            url.contains("dashscope") -> ThinkingOffField.ENABLE_THINKING_FALSE
            else -> null
        }
    }

    /** 只在用户选「不思考」时补发厂商关闭字段；其余档位原样返回，请求体与之前完全一致。 */
    private fun ChatCompletionRequest.withThinkingDisabled(effort: String?): ChatCompletionRequest {
        if (effort != "none") return this
        return when (thinkingOffField()) {
            ThinkingOffField.THINKING_DISABLED -> copy(thinking = ThinkingConfig("disabled"))
            ThinkingOffField.ENABLE_THINKING_FALSE -> copy(enable_thinking = false)
            null -> this
        }
    }

    // Codex 账号端点用顶层 instructions；普通 Responses 保留原有消息布局。
    internal val usesAccountInstructions: Boolean
        get() = credentialMode == CredentialMode.OAUTH && useResponseApi
    internal fun buildResponsesRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        stream: Boolean,
        fastMode: Boolean = false
    ): Map<String, Any?> {
        // 每次请求换一个 turn id（header 与请求体里的 codex 痕迹要一致）。
        codexTurnId = java.util.UUID.randomUUID().toString()
        val isDeepSeek = model.contains("deepseek", ignoreCase = true)
        val request = mutableMapOf<String, Any?>(
            "model" to model,
            // 官方 Responses 默认会在服务端留存会话上下文；显式关掉，避免服务端存储对话。
            "store" to false,
            "input" to buildResponsesInput(
                systemPrompt = if (usesAccountInstructions) "" else systemPrompt,
                systemRole = systemRoleForModel(),
                messages = messages,
                // DeepSeek 思考模式：带 tools 的请求必须把历史每轮的思考内容回传（同 Chat
                // Completions 那边的 reasoning_content）；官方/通用路径在存有合法快照时也会自动回传。
                includeReasoningItems = isDeepSeek
            )
        )
        if (usesAccountInstructions) request["instructions"] = systemPrompt
        buildResponsesTools(tools)?.let {
            request["tools"] = it
            request["tool_choice"] = "auto"
        }
        if (stream) request["stream"] = true
        if (fastMode) request["service_tier"] = "fast"
        normalizeReasoningEffort(reasoningEffort)?.let { effort ->
            if (isDeepSeek) {
                request["reasoning"] = mapOf("effort" to effort)
            } else {
                // OpenAI 官方/通用 Responses 规范：显式开启思考总结（summary: "auto"），
                // 并索取 encrypted_content 密文，供无状态多轮对话连续推理。
                request["reasoning"] = mapOf("effort" to effort, "summary" to "auto")
                request["include"] = listOf("reasoning.encrypted_content")
            }
        }
        // Responses 格式没有 thinking 开关：DeepSeek 在 Responses 端用 reasoning.effort="none" 关闭思考，
        // 而 Chat 端必须发 thinking 开关（在那边只发 none 会被服务端映射成思考模式）。
        // 仍然要求域名命中 DeepSeek：走到这里的中转站不一定接受该字段。
        if (reasoningEffort == "none" && isDeepSeek &&
            thinkingOffField() == ThinkingOffField.THINKING_DISABLED
        ) {
            request["reasoning"] = mapOf("effort" to "none")
        }
        // OpenAI 官方 Responses 原生支持 prompt_cache_key（同会话路由到同一缓存 shard）；
        // 自动管理缓存的服务（如 DeepSeek）会静默忽略该字段，不会报错。
        logSessionId?.let { request["prompt_cache_key"] = it }
        codexClientMetadata()?.let { request["client_metadata"] = it }
        return request
    }

    /**
     * Codex CLI 请求里带的客户端标识。部分中转站按客户端类型计费，只认带 Codex 痕迹的
     * 请求（光改 `originator` / `User-Agent` 不够）。
     *
     * 形状照 `codex exec` 0.163.0 实际发出的请求抄：请求体 `client_metadata` 七个键，
     * 其中 `x-codex-turn-metadata` 是一段内嵌的 JSON 字符串，header 里还会重发一份。
     * 触发条件是自定义请求头里写了 codex 系 originator——没这么配的 provider 不受影响。
     */
    private fun codexClientMetadata(): Map<String, String>? {
        if (!isCodexClient()) return null
        return CodexClientHeaders.clientMetadata(codexSessionId, codexInstallationId, codexTurnId, model)
    }

    /**
     * Responses API 的非流式请求。与 Chat Completions 的差异集中在三处：工具定义字段扁平、
     * 历史是 input item 序列（见 [buildResponsesInput]）、结果从 `output` 的顶层 item 解析
     * （工具调用是独立的 function_call item，不在 assistant 消息的 content 里）。
     */
    private suspend fun completeViaResponses(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ): AIResponse {
        val url = resolveApiUrl()
        val request = buildResponsesRequest(systemPrompt, messages, tools, reasoningEffort, stream = false, fastMode = fastMode)
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", url, request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, _ -> switchKeyOnFailure(e, triedKeys) != null }
            ) {
                withOAuthRefreshRetry {
                    api.createResponses(
                        url = resolveApiUrl(),
                        authorization = openAIAuthorizationHeader(),
                        extraHeaders = openAIRequestHeaders(extraHeaders()),
                        request = request
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            throw enriched
        }
        AILogger.logResponse(logSessionId, "OpenAI", response, seq)

        val parsed = parseResponsesOutput(response.get("output")?.takeIf { it.isJsonArray }?.asJsonArray)
        val usage = parseResponsesUsage(response.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject)
        val status = response.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        val incompleteReason = response.get("incomplete_details")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("reason")?.takeIf { it.isJsonPrimitive }?.asString
        return sanitizeTruncatedToolCalls(AIResponse(
            content = parsed.text,
            toolCalls = parsed.toolCalls,
            stopReason = responsesStopReason(status, incompleteReason, parsed.toolCalls.isNotEmpty()),
            reasoning = parsed.reasoning.takeIf { it.isNotEmpty() },
            thinkingBlocksJson = parsed.thinkingBlocksJson,
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            cachedInputTokens = usage.cachedInputTokens,
            cacheCreationTokens = usage.cacheCreationTokens,
            images = parsed.images,
            // response id 供上层（WebSocket 续传 / 调试）核对是同一轮的返回，取不到就为 null。
            responseId = response.get("id")?.takeIf { it.isJsonPrimitive }?.asString
        ))
    }

    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    // 必须用 channelFlow + send（而非 flow + emit）：首字节超时靠取消 attempt 作用域实现，
    // 取消信号可能落在挂起的 emit 上；flow{} 里恢复后再次 emit（如 Retrying/KeySwitched）会触发
    // Flow 异常透明性违规（IllegalStateException），channel 的 send 不受该检查约束。
    ): Flow<AIStreamChunk> = gatedStream(channelFlow {
        if (useResponseApi) {
            if (useResponseWebSocket && this@OpenAIAdapter.streamViaResponsesWebSocket(
                    this, systemPrompt, messages, tools, reasoningEffort, fastMode
                )) return@channelFlow
            coroutineContext.ensureActive()
            streamViaResponses(systemPrompt, messages, tools, reasoningEffort, fastMode)
            return@channelFlow
        }

        val openAIMessages = buildList {
            if (systemPrompt.isNotBlank()) {
                add(OpenAIChatMessage(role = systemRoleForModel(), content = systemPrompt))
            }
            addAll(convertToOpenAIMessages(messages))
        }
        val toolDefs = tools.takeIf { it.isNotEmpty() }?.map { tool ->
            OpenAIToolDefinition(
                function = OpenAIFunctionDefinition(
                    name = tool.name,
                    description = tool.description,
                    parameters = tool.toJsonSchema()
                )
            )
        }

        val url = resolveApiUrl()

        val request = ChatCompletionRequest(
            model = model,
            messages = openAIMessages,
            temperature = temperature,
            reasoning_effort = normalizeReasoningEffort(reasoningEffort),
            tools = toolDefs,
            tool_choice = if (toolDefs != null) "auto" else null,
            stream = true,
            stream_options = StreamOptions(include_usage = true),
            prompt_cache_key = if (chatCacheKeyEnabled) logSessionId else null,
            // 同上：不是所有兼容渠道都认这个字段，开启快速模式才发。
            service_tier = "fast".takeIf { fastMode }
        ).withThinkingDisabled(reasoningEffort)
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", url, request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "OpenAI", seq)

        // 流式请求整体可重试；重试前上层会收到 Retrying 事件并清空已展示文本。
        try {
            val triedKeys = mutableSetOf(currentKeyId())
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
                    withTimedSse(firstByteTimeoutMs, "chat") { firstContent, timing ->
            val textBuilder = StringBuilder()
            val budget = StreamBudget()
            // tool_call index -> 累积中的工具调用（保序）。
            val toolAccs = LinkedHashMap<Int, OpenAIToolAcc>()
            // 生图扩展：部分兼容服务在 delta.images 里整块返回图片（image_url 的 data URL）。
            val streamedImages = mutableListOf<AgentImage>()
            var finishReason: String? = null
            var streamInputTokens = 0
            var streamOutputTokens = 0
            var streamCachedInputTokens = 0
            var streamCacheCreationTokens = 0

            val body = withOAuthRefreshRetry {
                timing.awaitBody(firstContent,
                    api.streamChatCompletion(
                        url = resolveApiUrl(),
                        authorization = openAIAuthorizationHeader(),
                        extraHeaders = openAIRequestHeaders(extraHeaders()),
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
                    // 收到 [DONE] 即 break；部分兼容服务（第三方中转最常见）发完 finish_reason 就关流，
                    // 这种内容已完整、按正常结束收尾。既无终止事件又无 finish_reason 才算真断流，
                    // 抛异常交给重试，否则会用截断数据「正常完成」且不留错误日志。
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = reader.readLine()
                        if (line == null) {
                            if (finishReason != null) break
                            throw IOException(interruptedMessage("未收到 [DONE] 结束标记", rawHead.text()))
                        }
                        idleWatchdog.touch()
                        val data = timing.data(line, rawHead) ?: continue
                        sseLog.append(line)
                        if (data == "[DONE]") break
                        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                        obj.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.let { errObj ->
                            val code = errObj.get("code")?.takeIf { !it.isJsonNull }?.asString
                            val msg = errObj.get("message")?.takeIf { !it.isJsonNull }?.asString ?: "未知错误"
                            throw StreamApiException(code, msg)
                        }
                        // 单行 SSE 解析：不同上游/模型的字段类型偶有出入（如把对象写成数组、把字符串写成对象），
                        // Gson 的 getAsJsonObject/getAsJsonArray 在类型不符时会直接抛 ClassCastException，
                        // asString/asInt 对非原始值会抛 UnsupportedOperationException。
                        // 单行异常不应中断整条流——这里宽松解析，出错仅跳过该行；已累积的文本与后续行不受影响。
                        // 必须放行 CancellationException，否则会吞掉协程取消信号。
                        try {
                            obj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject?.let { u ->
                                streamInputTokens = u.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: streamInputTokens
                                streamOutputTokens = u.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: streamOutputTokens
                                val details = u.get("prompt_tokens_details")?.takeIf { it.isJsonObject }?.asJsonObject
                                streamCachedInputTokens = details?.get("cached_tokens")?.takeIf { !it.isJsonNull }?.asInt
                                    ?: u.get("prompt_cache_hit_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: streamCachedInputTokens
                                streamCacheCreationTokens = details?.get("cache_write_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: streamCacheCreationTokens
                            }
                            val choice = obj.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject ?: continue
                            // 结束标记必须先读：部分兼容服务末帧只带 finish_reason、没有 delta 字段。
                            choice.get("finish_reason")?.takeIf { !it.isJsonNull }?.asString?.let {
                                finishReason = it
                            }
                            val delta = choice.getAsJsonObject("delta") ?: continue

                            // 文字增量
                            delta.get("content")?.takeIf { !it.isJsonNull }?.asString?.let { c ->
                                if (c.isNotEmpty()) {
                                    budget.add(c)
                                    textBuilder.append(c)
                                    firstContent.receivedContent()
                                    onContent()
                                    send(timing.output(AIStreamChunk.TextDelta(c)))
                                }
                            }
                            // 思考过程增量：标准 OpenAI 走 reasoning_content，部分第三方兼容服务
                            // （如 mimo）走顶层 reasoning 或 reasoning_details（reasoning.text 数组）。
                            // 仅 UI 实时展示，不计入正文（思考不落库，重试时重新流出即可，无重复文本风险），
                            // 但收到即说明连接已活，取消首字节超时。
                            val reasoningText = delta.get("reasoning_content")?.takeIf { !it.isJsonNull }?.asString
                                ?: delta.get("reasoning")?.takeIf { !it.isJsonNull }?.asString
                                ?: delta.get("reasoning_details")?.takeIf { it.isJsonArray }?.asJsonArray
                                    ?.joinToString("") { el ->
                                        el.asJsonObject.get("text")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                    }
                            if (!reasoningText.isNullOrEmpty()) {
                                budget.add(reasoningText)
                                firstContent.receivedContent()
                                onContent()
                                send(timing.output(AIStreamChunk.ReasoningDelta(reasoningText)))
                            }
                            // 工具调用增量：按 index 聚合 id/name/arguments 片段。
                            // 有些模型（如 DeepSeek）在后续增量 chunk 中只传 arguments 片段，
                            // id 和 name 为空字符串 ""，不应覆盖已收到的有效值——否则首次 chunk
                            // 收到的完整 id/name 会被后续空值清空，导致 ToolCall 丢失。
                            delta.getAsJsonArray("tool_calls")?.takeIf { it.size() > 0 }?.let {
                                firstContent.receivedContent()
                                onContent()
                            }
                            delta.getAsJsonArray("tool_calls")?.forEach { el ->
                                val tc = el.asJsonObject
                                val idx = tc.get("index")?.asInt ?: 0
                                val acc = toolAccs.getOrPut(idx) { OpenAIToolAcc() }
                                // 仅在 id/name 非空时更新，避免增量 chunk 的空值覆盖首 chunk 的有效值
                                tc.get("id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let { acc.id = it }
                                tc.getAsJsonObject("function")?.let { fn ->
                                    fn.get("name")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let { name ->
                                        // 首次拿到工具名（后续增量只给 arguments 片段）：通知 UI
                                        // 「模型准备调什么」，免得长参数流式期间一直停在「正在思考」
                                        if (acc.name.isEmpty()) send(timing.output(AIStreamChunk.ToolCallDeclared(name)))
                                        acc.name = name
                                    }
                                    fn.get("arguments")?.takeIf { !it.isJsonNull }?.asString?.let { piece ->
                                        budget.add(piece)
                                        acc.args.append(piece)
                                        acc.progress.sample(acc.name, acc.args)?.let { send(it) }
                                    }
                                }
                            }
                            // 生图扩展：图片整块到达、无增量，累积待 Final 交工作流落盘。
                            delta.getAsJsonArray("images")?.forEach { el ->
                                val img = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                                img.toOpenAIAgentImage()?.let { image ->
                                    streamedImages.add(image)
                                    firstContent.receivedContent()
                                    onContent()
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

            val toolCalls = toolAccs.values
                .filter { it.id.isNotEmpty() || it.name.isNotEmpty() }
                .map { acc -> ToolCall(id = acc.id, name = acc.name, arguments = parseToolArguments(acc.args.toString())) }
            val response = AIResponse(content = textBuilder.toString(), toolCalls = toolCalls, stopReason = finishReason,
                inputTokens = streamInputTokens, outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens,
                cacheCreationTokens = streamCacheCreationTokens, images = streamedImages)
            send(timing.output(AIStreamChunk.Final(sanitizeTruncatedToolCalls(response))))
                    }
            },
            onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            throw enriched
        } finally {
            // 无论成功/失败/取消，把已收到的原始 SSE 落盘（重试时会从上次中断处续写）。
            sseLog.finish()
        }
    }.flowOn(Dispatchers.IO))

    /**
     * Responses API 的流式请求。与 Chat Completions 的 delta 帧不同，这里是语义事件流（见
     * [ResponsesStreamAccumulator]），且**官方不发 `[DONE]`**：结束只能按 response.completed /
     * incomplete / failed 判定。沿用旧的“没收到 [DONE] 就报断流”会把正常结束当成错误，
     * 故这里以 [ResponsesStreamAccumulator.terminated] 作为退出条件，读到流尾仍未终止才算被截断。
     */
    private suspend fun ProducerScope<AIStreamChunk>.streamViaResponses(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        fastMode: Boolean
    ) {
        val url = resolveApiUrl()
        val request = buildResponsesRequest(systemPrompt, messages, tools, reasoningEffort, stream = true, fastMode = fastMode)
        val seq = AILogger.logRequest(logSessionId, "OpenAI", model, "POST", url, request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "OpenAI", seq)
        try {
            val triedKeys = mutableSetOf(currentKeyId())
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
                    withTimedSse(firstByteTimeoutMs, "responses") { firstContent, timing ->
                    val acc = ResponsesStreamAccumulator()
                    val argProgress = ToolArgProgressSampler()

                    val body = withOAuthRefreshRetry {
                        timing.awaitBody(firstContent,
                            api.streamResponses(
                                url = resolveApiUrl(),
                                authorization = openAIAuthorizationHeader(),
                                extraHeaders = openAIRequestHeaders(extraHeaders()),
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
                            while (!acc.terminated) {
                                coroutineContext.ensureActive()
                                val line = reader.readLine() ?: throw IOException(
                                    interruptedMessage("未收到 response.completed 结束事件", rawHead.text())
                                )
                                idleWatchdog.touch()
                                val data = timing.data(line, rawHead) ?: continue
                                sseLog.append(line)
                                // 官方 Responses 不发 [DONE]，但部分兼容服务会补发，收到即视为流结束。
                                if (data == "[DONE]") break
                                val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                                // 参数进度：累加器只管聚合，进度在这里旁路数长度。
                                sampleResponsesArgProgress(obj, argProgress)?.let { send(it) }
                                obj.get("error")?.takeIf { it.isJsonObject }?.asJsonObject?.let { errObj ->
                                    val code = errObj.get("code")?.takeIf { !it.isJsonNull }?.asString
                                    val msg = errObj.get("message")?.takeIf { !it.isJsonNull }?.asString ?: "未知错误"
                                    throw StreamApiException(code, msg)
                                }
                                // 单个事件的字段类型异常不应废掉整条流，只跳过该事件；
                                // 但 StreamApiException（response.failed）与取消信号必须放行。
                                val delta = try {
                                    acc.accept(obj).also {
                                        if (acc.receivedContent) {
                                            firstContent.receivedContent()
                                            onContent()
                                        }
                                    }
                                } catch (e: StreamApiException) {
                                    throw e
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    coroutineContext.ensureActive()
                                    null
                                }
                                when (delta) {
                                    is ResponsesDelta.Text -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(timing.output(AIStreamChunk.TextDelta(delta.text)))
                                    }
                                    // 思考增量仅用于 UI 展示，不计入正文；收到即说明连接已活，取消首字节超时。
                                    is ResponsesDelta.Reasoning -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(timing.output(AIStreamChunk.ReasoningDelta(delta.text)))
                                    }
                                    // 工具名先于参数到达：通知 UI 提前把状态换成具体场景
                                    is ResponsesDelta.ToolCallDeclared -> {
                                        firstContent.receivedContent()
                                        onContent()
                                        send(timing.output(AIStreamChunk.ToolCallDeclared(delta.name)))
                                    }
                                    null -> {}
                                }
                            }
                        } finally {
                            idleWatchdog.cancel()
                            closeHandle?.dispose()
                        }
                    }

                    send(timing.output(AIStreamChunk.Final(sanitizeTruncatedToolCalls(acc.toResponse()))))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "OpenAI", enriched, seq)
            throw enriched
        } finally {
            sseLog.finish()
        }
    }

    /** 流式过程中按 index 累积的工具调用状态。 */
    private class OpenAIToolAcc {
        var id = ""
        var name = ""
        val args = StringBuilder()
        val progress = ToolArgProgressThrottle()
    }

    private fun convertToOpenAIMessages(messages: List<AgentMessage>): MutableList<OpenAIChatMessage> {
        val raw = messages.map { message ->
            when (message) {
                is AgentMessage.UserMessage -> OpenAIChatMessage(
                    role = "user",
                    content = message.toOpenAIUserContent()
                )
                is AgentMessage.AssistantMessage -> {
                    val toolCalls = if (message.toolCalls.isNotEmpty()) {
                        message.toolCalls.map { convertToOpenAIToolCall(it) }
                    } else null
                    // DeepSeek 思考模式要求 assistant 消息的 reasoning_content 字段必须存在
                    // （即使是空串也要带上），否则工具调用轮回传时 API 报 400。
                    val reasoningContent = if (model.contains("deepseek", ignoreCase = true)) {
                        message.reasoning
                    } else {
                        message.reasoning.ifEmpty { null }
                    }
                    OpenAIChatMessage(
                        role = "assistant",
                        content = message.content,
                        tool_calls = toolCalls,
                        reasoning_content = reasoningContent
                    )
                }
                is AgentMessage.ToolResultMessage -> {
                    // 文件类工具喂模型用精简投影文本（减少完整 diff 回传的 token），UI/持久化仍走完整 result。
                    val modelText = message.modelResult
                        ?: modelToolResultText(message.toolName, message.result)
                        ?: message.result
                    val content: Any = if (message.images.isNotEmpty()) {
                        val parts = mutableListOf<Map<String, Any>>()
                        if (modelText.isNotBlank()) {
                            parts.add(mapOf("type" to "text", "text" to modelText))
                        }
                        message.images.forEach { image ->
                            parts.add(image.toOpenAIImagePart())
                        }
                        parts
                    } else {
                        modelText
                    }
                    OpenAIChatMessage(
                        role = "tool",
                        content = content,
                        tool_call_id = message.id
                    )
                }
            }
        }

        // 防御性清理：保证 assistant(tool_calls) 与其 tool 响应消息按 tool_call_id 一一配对并紧跟，
        // 避免上游 400。可能破坏配对的场景：
        // 1) 并发/异步工具结果乱序落位（如 askUserQuestion 阻塞等待期间其他工具结果插队），
        //    assistant(tool_calls) 与其响应被其他消息隔开 → 将匹配的 tool 响应吸附回紧跟其后；
        // 2) 孤立 tool 消息（前驱 assistant 无 tool_calls，如上下文压缩导致配对断裂）→ 跳过，
        //    否则 OpenAI 报 "Messages with role 'tool' must be a response to a preceding
        //    message with 'tool_calls'"；
        // 3) assistant 声明的 tool_calls 无对应响应（如用户拒绝导致部分调用未执行）→ 裁剪，
        //    否则 OpenAI 报 "insufficient tool messages following tool_calls message"。
        val cleaned = mutableListOf<OpenAIChatMessage>()
        val consumed = BooleanArray(raw.size)
        for (i in raw.indices) {
            if (consumed[i]) continue
            val msg = raw[i]
            if (msg.role == "assistant" && msg.tool_calls?.isNotEmpty() == true) {
                val remaining = msg.tool_calls!!.map { it.id }.toMutableSet()
                val matchedTools = mutableListOf<OpenAIChatMessage>()
                for (j in i + 1 until raw.size) {
                    if (consumed[j]) continue
                    val m = raw[j]
                    if (m.role == "tool" && m.tool_call_id != null && m.tool_call_id in remaining) {
                        matchedTools.add(m)
                        consumed[j] = true
                        remaining.remove(m.tool_call_id)
                        if (remaining.isEmpty()) break
                    }
                }
                val keptCalls = if (remaining.isEmpty()) msg.tool_calls
                else msg.tool_calls!!.filter { it.id !in remaining }
                cleaned.add(if (keptCalls === msg.tool_calls) msg else msg.copy(tool_calls = keptCalls.ifEmpty { null }))
                cleaned.addAll(matchedTools)
            } else if (msg.role == "tool") {
                consumed[i] = true // 孤立 tool 消息，跳过
            } else {
                cleaned.add(msg)
            }
        }
        return cleaned
    }

    private fun AgentMessage.UserMessage.toOpenAIUserContent(): Any {
        if (images.isEmpty()) return content

        val parts = mutableListOf<Map<String, Any>>()
        if (content.isNotBlank()) {
            parts.add(mapOf("type" to "text", "text" to content))
        }
        images.forEach { image ->
            parts.add(image.toOpenAIImagePart())
        }
        return parts
    }

    private fun AgentImage.toOpenAIImagePart(): Map<String, Any> = mapOf(
        "type" to "image_url",
        "image_url" to mapOf(
            "url" to "data:$mimeType;base64,$base64Data",
            "detail" to "auto"
        )
    )

    /** `data:` URL（base64 内嵌）→ AgentImage；远程 URL / 非 base64 / 非法一律返回 null。 */
    private fun dataUrlToAgentImage(url: String): AgentImage? {
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val header = url.substring(5, comma)
        if (!header.contains(";base64", ignoreCase = true)) return null
        val mime = header.substringBefore(';').ifBlank { "image/png" }
        val data = url.substring(comma + 1)
        if (data.isBlank()) return null
        return AgentImage(mimeType = mime, base64Data = data)
    }

    /** 流式 delta.images 里的单个元素 → AgentImage。 */
    private fun com.google.gson.JsonObject.toOpenAIAgentImage(): AgentImage? {
        val url = when (val img = get("image_url")) {
            is com.google.gson.JsonPrimitive -> img.asString
            is com.google.gson.JsonObject -> img.get("url")?.takeIf { it.isJsonPrimitive }?.asString
            else -> null
        } ?: return null
        return dataUrlToAgentImage(url)
    }

    /** 非流式 message.images 的单个图片项 → AgentImage。 */
    private fun OpenAIImagePart.toAgentImage(): AgentImage? {
        val url = image_url?.url ?: return null
        return dataUrlToAgentImage(url)
    }

    /**
     * OpenAI chat completion 返回的 content 可能是字符串或数组（多模态/生图模型）。
     * 数组元素里可能含 image_url 的 base64 data URL（几 MB），直接 toString() 会把整段 base64
     * 当成 assistant 文本落库，撑爆 SQLite CursorWindow 导致启动崩溃。这里只提取文本部分，
     * 图片只保留说明/远程 URL 引用，绝不把 base64 写进 content。
     */
    private fun Any?.asTextContent(): String = when (this) {
        null -> ""
        is String -> this
        is List<*> -> extractTextFromContentParts(this)
        else -> toString()
    }

    private fun extractTextFromContentParts(parts: List<*>): String {
        val text = StringBuilder()
        for (part in parts) {
            when (part) {
                is Map<*, *> -> {
                    when (val type = part["type"] as? String) {
                        "text", "input_text", "output_text" -> {
                            (part["text"] as? String)?.let { text.append(it) }
                        }
                        "image_url" -> {
                            val url = when (val img = part["image_url"]) {
                                is String -> img
                                is Map<*, *> -> img["url"] as? String
                                else -> null
                            }
                            if (url != null && url.startsWith("data:image", ignoreCase = true)) {
                                text.append("\n[图片已省略：内嵌图片数据过大]")
                            } else if (!url.isNullOrBlank()) {
                                text.append("\n[图片：").append(url).append("]")
                            }
                        }
                        "input_image" -> {
                            text.append("\n[图片已省略：内嵌图片数据过大]")
                        }
                        else -> {}
                    }
                }
                is String -> text.append(part)
                else -> {}
            }
        }
        return text.toString()
    }

    private fun convertToToolCall(openAIToolCall: OpenAIToolCall): ToolCall {
        val argumentsJson = parseToolArguments(openAIToolCall.function.arguments)
        return ToolCall(
            id = openAIToolCall.id,
            name = openAIToolCall.function.name,
            arguments = argumentsJson
        )
    }

    private fun convertToOpenAIToolCall(toolCall: ToolCall): OpenAIToolCall {
        return OpenAIToolCall(
            id = toolCall.id,
            type = "function",
            function = com.aharou.feature.agent.data.remote.openai.OpenAIFunctionCall(
                name = toolCall.name,
                arguments = JsonObject(toolCall.arguments).toString()
            )
        )
    }
}

/** 旁路一次性调用的兼容客户端：不进 Hilt 的装配路径，也不开 WebSocket。 */
private val fallbackHttpClient: OkHttpClient by lazy { OkHttpClient.Builder().build() }

