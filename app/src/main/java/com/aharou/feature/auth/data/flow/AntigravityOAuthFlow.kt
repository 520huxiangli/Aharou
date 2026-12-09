package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind

/**
 * Google Antigravity 登录。流程参考 OpenMinis auth/AntigravityOAuthManager.kt（GPL-3.0）。
 *
 * 与 Gemini 同一套 Google OAuth，但 client id、回调端口（8086）与额外 scope 不同；
 * client secret 同样必须由用户自备。
 */
class AntigravityOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : LoopbackPkceFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.ANTIGRAVITY
    override val authUrl = "https://accounts.google.com/o/oauth2/v2/auth"
    override val tokenUrl = "https://oauth2.googleapis.com/token"
    override val clientId = "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com"
    override val callbackPort = 8086
    override val fallbackPorts = listOf(8088)
    override val redirectPath = "/oauth2callback"
    override val scopes =
        "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile " +
            "https://www.googleapis.com/auth/cclog " +
            "https://www.googleapis.com/auth/experimentsandconfigs"
    override val tokenBody = TokenBody.FORM
    override val requiresClientSecret = true

    override fun extraAuthParams(state: String, nonce: String): Map<String, String> = mapOf(
        "access_type" to "offline",
        "prompt" to "consent"
    )

    override suspend fun accountLabel(credential: OAuthCredential): String? =
        googleUserEmail(http, credential) ?: credential.accountLabel
}
