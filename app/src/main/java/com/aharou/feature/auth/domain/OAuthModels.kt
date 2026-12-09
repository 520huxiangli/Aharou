package com.aharou.feature.auth.domain

import com.aharou.feature.settings.domain.model.ProviderType

/**
 * 支持的供应商 OAuth 登录族。
 *
 * [providerType] 是该登录方式接入 Aharou 后应使用的 adapter 族；[suggestedBaseUrl] 供 UI 建供应商时预填。
 * 流程参考 OpenMinis auth/（GPL-3.0），端点与 client id 按对方实现照抄。
 */
enum class ProviderOAuthKind(
    val providerType: ProviderType,
    val suggestedBaseUrl: String,
    val suggestedDefaultModel: String,
    val usesDeviceCode: Boolean,
    val requiresClientSecret: Boolean,
    /** OpenAI 系只有 Codex 这一族必须走 Responses API。 */
    val forcesResponsesApi: Boolean
) {
    CLAUDE(
        providerType = ProviderType.ANTHROPIC,
        suggestedBaseUrl = "https://api.anthropic.com/",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = false,
        forcesResponsesApi = false
    ),
    OPENAI_CODEX(
        providerType = ProviderType.OPENAI,
        suggestedBaseUrl = "https://chatgpt.com/backend-api/codex/",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = false,
        forcesResponsesApi = true
    ),
    GEMINI(
        providerType = ProviderType.GEMINI,
        suggestedBaseUrl = "https://generativelanguage.googleapis.com/",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = true,
        forcesResponsesApi = false
    ),
    XAI(
        providerType = ProviderType.OPENAI,
        suggestedBaseUrl = "https://api.x.ai/v1",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = false,
        forcesResponsesApi = false
    ),
    KIMI(
        providerType = ProviderType.OPENAI,
        suggestedBaseUrl = "https://api.kimi.com/coding",
        suggestedDefaultModel = "",
        usesDeviceCode = true,
        requiresClientSecret = false,
        forcesResponsesApi = false
    ),
    GITHUB_COPILOT(
        providerType = ProviderType.OPENAI,
        suggestedBaseUrl = "https://api.githubcopilot.com",
        suggestedDefaultModel = "",
        usesDeviceCode = true,
        requiresClientSecret = false,
        forcesResponsesApi = false
    ),
    OPENROUTER(
        providerType = ProviderType.OPENAI,
        suggestedBaseUrl = "https://openrouter.ai/api/v1",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = false,
        forcesResponsesApi = false
    ),
    ANTIGRAVITY(
        providerType = ProviderType.GEMINI,
        suggestedBaseUrl = "https://cloudcode-pa.googleapis.com",
        suggestedDefaultModel = "",
        usesDeviceCode = false,
        requiresClientSecret = true,
        forcesResponsesApi = false
    )
}

/** 登录失败原因。UI 按它映射本地化文案，不直接展示异常 message。 */
enum class OAuthErrorCode {
    /** Gemini / Antigravity 需要用户自备 Google client secret，且当前未配置。 */
    MISSING_CLIENT_SECRET,
    /** 本地回调端口都被占用。 */
    PORT_UNAVAILABLE,
    /** 网络不可达、DNS 失败、超时。 */
    NETWORK,
    /** 用户在授权页拒绝，或服务端返回 access_denied。 */
    AUTHORIZATION_DENIED,
    /** 授权码 / 设备码过期。 */
    EXPIRED,
    /** 服务端明确拒绝（4xx，非拒绝类错误）。 */
    PROVIDER_REJECTED,
    /** 响应格式异常（缺 access_token、state 不匹配等）。 */
    INVALID_RESPONSE,
    /** 用户取消。 */
    CANCELLED,
    /** 当前供应商不支持 OAuth。 */
    NOT_SUPPORTED,
    /** 刷新被拒，需要重新登录。 */
    NEEDS_REAUTH,
    INTERNAL
}

class OAuthException(
    val code: OAuthErrorCode,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** 登录流程的可观察状态，供设置页做进度展示。 */
sealed interface OAuthLoginState {
    data object Idle : OAuthLoginState

    /**
     * 已打开浏览器，等待用户授权。
     * 设备码流程带 [userCode] 与 [verificationUri]；回环流程两者为 null。
     */
    data class AwaitingBrowser(
        val userCode: String? = null,
        val verificationUri: String? = null,
        val expiresAtMillis: Long? = null
    ) : OAuthLoginState

    /** 已拿到回调 / 设备码确认，正在换 token。 */
    data object Completing : OAuthLoginState

    data class Success(val accountLabel: String?) : OAuthLoginState

    data class Failure(val code: OAuthErrorCode, val detail: String?) : OAuthLoginState
}

/** 单个供应商的 OAuth 登录状态快照，供设置页展示「已连接 / 需重新登录」。 */
data class OAuthStatus(
    val connected: Boolean,
    val needsReauth: Boolean,
    val accountLabel: String?,
    val kind: ProviderOAuthKind?
)
