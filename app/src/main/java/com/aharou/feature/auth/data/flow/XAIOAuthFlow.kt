package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind

/**
 * xAI 登录。流程参考 OpenMinis auth/XAIOAuthManager.kt（GPL-3.0）。
 *
 * - redirect 必须用 `127.0.0.1`（服务端按注册值精确匹配，localhost 会被拒）；
 * - PKCE verifier 用 hex 形式；换 token 时要一并回传 code_challenge；
 * - 授权参数带 nonce / plan / referrer。
 */
class XAIOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : LoopbackPkceFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.XAI
    override val authUrl = "https://auth.x.ai/oauth/authorize"
    override val tokenUrl = "https://auth.x.ai/oauth/token"
    override val clientId = "b1a00492-073a-47ea-816f-4c329264a828"
    override val callbackPort = 56121
    override val fallbackPorts = listOf(56122)
    override val redirectPath = "/callback"
    override val redirectHost = "127.0.0.1"
    override val scopes = "openid profile email offline_access grok-cli:access api:access"
    override val tokenBody = TokenBody.FORM
    override val useHexPkce = true
    override val echoChallengeInTokenRequest = true

    override fun extraAuthParams(state: String, nonce: String): Map<String, String> = mapOf(
        "nonce" to nonce,
        "plan" to "generic",
        "referrer" to "aharou"
    )

    override suspend fun accountLabel(credential: OAuthCredential): String? =
        claim(jwtClaims(credential.idToken), "email")
            ?: claim(jwtClaims(credential.accessToken), "email")
}
