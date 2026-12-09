package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.gemini.GeminiApi
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.middleware.applyProviderMiddleware
import com.aharou.feature.agent.domain.middleware.applyProviderParamOverrides
import com.aharou.feature.auth.domain.ProviderOAuthKind
import com.aharou.feature.auth.domain.ProviderOAuthService
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ProviderKeyRotator
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient

/**
 * 按提供商配置装配一个新的 [AIProvider] 实例。
 *
 * 调用方传入 [scopeId] 作为 Key 粘性与 AI 日志的上下文：主会话用会话 id，
 * 插件模型句柄用插件/句柄作用域。每次调用都创建独立实例，不复用主对话的 Provider。
 */
@Singleton
class ProviderInstanceFactory @Inject constructor(
    private val openAIApi: OpenAIApi,
    private val okHttpClient: OkHttpClient,
    private val anthropicApi: AnthropicApi,
    private val geminiApi: GeminiApi,
    private val keyRotator: ProviderKeyRotator,
    private val modelMetadataService: ModelMetadataService,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter
) {

    /**
     * OAuth 登录服务。用字段注入而不是构造参数：工作流里有手动 new 工厂的兜底路径，
     * 构造参数一变那条路径就得同步改；手动实例拿不到时这里为 null，OAuth 供应商会给出明确错误。
     */
    @Inject
    lateinit var providerOAuthService: ProviderOAuthService

    suspend fun create(config: AIProviderConfig, scopeId: String?): AIProvider {
        val provider: AIProvider = when (config.type) {
            ProviderType.ANTHROPIC -> AnthropicAdapter(anthropicApi).also {
                it.cacheBreakpointsEnabled = config.anthropicCacheBreakpoints
            }
            ProviderType.GEMINI -> GeminiAdapter(geminiApi)
        else -> OpenAIAdapter(openAIApi, okHttpClient).also {
                it.chatCacheKeyEnabled = config.openaiChatCacheKey
            }
        }
        // OAuth 登录的供应商不走多 Key 轮换：凭据只有一个，刷新由 auth 层串行化。
        val oauthService = if (::providerOAuthService.isInitialized) providerOAuthService else null
        var oauthKind: ProviderOAuthKind? = null
        if (config.credentialType == com.aharou.feature.settings.domain.model.ProviderCredentialType.OAUTH) {
            if (oauthService == null) {
                throw IllegalStateException("OAuth 登录服务未初始化，无法使用 OAuth 供应商「${config.name}」")
            }
            provider.credentialMode = CredentialMode.OAUTH
            provider.apiKey = ""
            provider.keyEntry = null
            provider.keySwitcher = null
            val tokenSource = oauthService.tokenSource(config.id)
            oauthKind = tokenSource.oauthKind()
            provider.oauthTokenProvider = { forceRefresh -> tokenSource.accessToken(forceRefresh) }
            provider.oauthHeaderProvider = { tokenSource.extraHeaders() }
            provider.baseUrl = config.baseUrl
        } else {
            // 多 Key 由轮换器决定本次用哪个（同一作用域内粘住）；无 Key 供应商（免鉴权本地网关等）置空照发。
            val activeKeys = config.effectiveApiKeys
            val activeEntry = keyRotator.activeKey(config, scopeId)
            provider.apiKey = activeEntry?.value
                ?: if (activeKeys.isEmpty()) "" else throw IllegalStateException("「${config.name}」的 Key 均在冷却中，请稍后重试")
            provider.keyEntry = activeEntry
            // 只有真正的多 Key 才需要自动切换：单 Key 冷却后没有可切换目标，只会把用户锁死一段时间。
            val keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? =
                if (activeKeys.size > 1) {
                    { error, failedKey, triedKeys ->
                        if (!error.isKeySwitchFailure(config.effectiveKeySwitchStatusCodes)) {
                            null
                        } else {
                            // 额度耗尽用长冷却：这类 Key 不会几分钟就恢复，否则会被周期性反复重试。
                            val switched = keyRotator.reportFailure(
                                config.id, scopeId, failedKey, triedKeys,
                                quotaExhausted = error.isQuotaExhausted()
                            )
                            if (switched == null) {
                                // 原始异常此处确定被丢弃，读走 errorBody 无副作用；enrich 后 message 才带上游响应体 detail
                                val e = error.enrichWithHttpErrorBody()
                                throw AllKeysFailedException(
                                    "「${config.name}」的 ${activeKeys.size} 个 Key 均失败：${e.message ?: e.javaClass.simpleName}",
                                    e
                                )
                            }
                            KeySwitchOutcome(
                                newKey = switched.newEntry.value,
                                newIndex = switched.newIndex,
                                total = switched.total,
                                newBaseUrl = config.baseUrlForEntry(switched.newEntry),
                                newEntry = switched.newEntry
                            )
                        }
                    }
                } else {
                    null
                }
            provider.keySwitcher = keySwitcher
            provider.baseUrl = activeEntry?.let { config.baseUrlForEntry(it) } ?: config.baseUrlForKey(provider.apiKey)
        }
        // 声明式中间件：模型映射只改真正发出去的模型名，UI/会话仍显示用户选的原名。
        provider.model = applyProviderMiddleware(
            config.requestMiddleware, config.id, config.type.name, config.effectiveModel, ""
        ).actualModel
        provider.useFullUrl = config.useFullUrl
        // OAuth 各家的聊天端点不是同一套版本路径：Codex 是 /backend-api/codex/responses（无 /v1），
        // Copilot 是 /chat/completions；这里用完整 URL 覆盖，避免 OpenAIAdapter 再拼 v1。
        if (oauthKind != null && provider.baseUrl.isBlank()) {
            provider.baseUrl = oauthKind.suggestedBaseUrl
        }
        when (oauthKind) {
            ProviderOAuthKind.OPENAI_CODEX -> {
                provider.useFullUrl = true
                provider.baseUrl = "https://chatgpt.com/backend-api/codex/responses"
            }
            ProviderOAuthKind.GITHUB_COPILOT -> {
                provider.useFullUrl = true
                provider.baseUrl = "https://api.githubcopilot.com/chat/completions"
            }
            else -> Unit
        }
        // OpenAI 系 OAuth（Codex）只能走 Responses API；xAI / Kimi / Copilot 等仍用 Chat Completions。
        provider.useResponseApi = when {
            oauthKind == ProviderOAuthKind.GITHUB_COPILOT -> false
            oauthKind != null -> oauthKind.forcesResponsesApi
            else -> config.useResponseApi
        }
        provider.useResponseWebSocket = provider.useResponseApi && config.useResponseWebSocket
        provider.providerId = config.id
        provider.requestConcurrencyLimiter = requestConcurrencyLimiter
        provider.maxConcurrentRequests = config.maxConcurrentRequests
        provider.logSessionId = scopeId?.takeIf { it.isNotBlank() }
        provider.customHeaders = config.customHeaders
        val metadata = modelMetadataService.resolve(config.id, config.type, config.effectiveModel)
        // 模型元数据的输出上限（models.dev limit.output）：不传时 Anthropic 会把输出卡在 adapter 兜底值上。
        provider.maxOutputTokens = metadata.outputTokens
        // 元数据说不接受自定义温度就不发该字段（kimi-k3、gpt-5 系带了直接 400）；允许的只发官方固定值。
        provider.temperature = if (metadata.supportsCustomTemperature) fixedTemperature(config.effectiveModel) else null
        applyProviderParamOverrides(config.requestMiddleware, config.id, config.type.name, provider.model, provider)
        provider.firstByteTimeoutMs = generalSettingsRepository.firstByteTimeoutMs()
        provider.streamIdleTimeoutMs = generalSettingsRepository.streamIdleTimeoutMs()
        provider.maxNetworkRetries = generalSettingsRepository.maxNetworkRetries()
        return provider
    }
}
