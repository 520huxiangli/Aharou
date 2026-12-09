package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.ClaudeCliFingerprint
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind

/**
 * Anthropic Claude Code 登录。流程参考 OpenMinis auth/（GPL-3.0）。
 *
 * 差异点（照参考实现）：
 * - token 端点收 JSON 且要求回传 state；
 * - PKCE 用 96 字节；
 * - 回调端口 54545；
 * - 聊天请求需要 anthropic-beta 带 oauth-2025-04-20（由 AnthropicAdapter 合并）。
 */
class ClaudeOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : LoopbackPkceFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.CLAUDE
    override val authUrl = "https://claude.ai/oauth/authorize"
    override val tokenUrl = "https://claude.ai/v1/oauth/token"
    override val clientId = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
    override val callbackPort = 54545
    override val fallbackPorts = listOf(54546)
    override val redirectPath = "/callback"
    override val scopes = "org:create_api_key user:profile user:inference"
    override val pkceByteLength = 96
    override val tokenBody = TokenBody.JSON
    override val includeStateInTokenRequest = true

    /** token 与 refresh 请求必须像官方 CLI，否则会被 Cloudflare 拦截并返回 HTML 验证页。 */
    override val tokenHeaders: Map<String, String> = ClaudeCliFingerprint.HEADERS

    override suspend fun accountLabel(credential: OAuthCredential): String? =
        claim(jwtClaims(credential.idToken), "email")
            ?: claim(jwtClaims(credential.accessToken), "email")
}
