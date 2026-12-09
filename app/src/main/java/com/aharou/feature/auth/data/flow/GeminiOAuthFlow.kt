package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind

/**
 * Google Gemini 登录。流程参考 OpenMinis auth/GeminiOAuthManager.kt（GPL-3.0）。
 *
 * client id 是固定的公开 id，但 Google 的 token 端点要求配对的 client secret；
 * 参考实现里的 `GOCSPX-xxx` 是占位符，必须由用户在设置里自备，未配置时登录直接失败。
 * token 端点收 form-urlencoded，回调端口 8085。
 */
class GeminiOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : LoopbackPkceFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.GEMINI
    override val authUrl = "https://accounts.google.com/o/oauth2/v2/auth"
    override val tokenUrl = "https://oauth2.googleapis.com/token"
    override val clientId = "681255809395-oo8ft2oprdrnp9e3aqf6av3hmdib135j.apps.googleusercontent.com"
    override val callbackPort = 8085
    override val fallbackPorts = listOf(8087)
    override val redirectPath = "/oauth2callback"
    override val scopes =
        "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile"
    override val tokenBody = TokenBody.FORM
    override val requiresClientSecret = true

    override fun extraAuthParams(state: String, nonce: String): Map<String, String> = mapOf(
        "access_type" to "offline",
        "prompt" to "consent"
    )

    override suspend fun accountLabel(credential: OAuthCredential): String? =
        googleUserEmail(http, credential) ?: credential.accountLabel
}

/** Google userinfo 的邮箱；失败返回 null（不影响登录结果）。 */
internal suspend fun googleUserEmail(http: OAuthHttp, credential: OAuthCredential): String? {
    val response = runCatching {
        http.getJson(
            "https://www.googleapis.com/oauth2/v1/userinfo",
            mapOf("Authorization" to "Bearer ${credential.accessToken}")
        )
    }.getOrNull() ?: return null
    if (!response.isSuccess) return null
    return response.jsonOrNull()?.optString("email", "")?.takeIf { it.isNotEmpty() }
}
