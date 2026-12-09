package com.aharou.feature.auth.domain

/**
 * Agent 请求层取 OAuth 凭据的唯一入口。
 *
 * 实现负责提前刷新、并发合并与刷新失败分类；调用方不得自行缓存返回的 token。
 * 取不到或刷新被拒时抛 [OAuthReauthRequiredException]，由 adapter 转成明确的「需要重新登录」错误，
 * 不允许静默返回空串继续发请求。
 */
interface OAuthTokenSource {
    suspend fun accessToken(forceRefresh: Boolean = false): String

    /** 本次请求附带的额外头（OpenAI 的 Chatgpt-Account-Id、Copilot 的编辑器标识等）。 */
    suspend fun extraHeaders(): Map<String, String> = emptyMap()

    /** 该凭据来自哪种登录方式；请求层据此决定端点形态（如 Codex 的 Responses）。 */
    fun oauthKind(): ProviderOAuthKind? = null

    /** 已登录账号展示名；未取到为 null。 */
    fun accountLabel(): String? = null
}

class OAuthReauthRequiredException(message: String, cause: Throwable? = null) : Exception(message, cause)
