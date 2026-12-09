package com.aharou.feature.auth.data.flow

import android.content.Context
import android.net.Uri
import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.data.OAuthBrowserLauncher
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthForegroundGate
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.data.OAuthLogRedaction
import com.aharou.feature.auth.data.OAuthLoopbackServer
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import com.aharou.feature.auth.domain.OAuthLoginState
import com.aharou.feature.auth.domain.ProviderOAuthKind
import org.json.JSONObject

/**
 * OpenRouter 登录。流程参考 OpenMinis auth/OpenRouterOAuthManager.kt（GPL-3.0）。
 *
 * 不是标准 OAuth：callback_url 是动态的，授权码只能换一次，换回来的是永久 API Key。
 * 因此结果由上层按普通 api_key 存，不写 OAuth 凭据列。
 */
class OpenRouterOAuthFlow(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") secrets: OAuthClientSecretStore,
    private val http: OAuthHttp
) : OAuthFlow {

    override val kind = ProviderOAuthKind.OPENROUTER

    override suspend fun login(onState: (OAuthLoginState) -> Unit): OAuthCredential {
        val (verifier, challenge) = pkcePair(64)
        val server = OAuthLoopbackServer(CALLBACK_PORT, FALLBACK_PORTS, CALLBACK_PATH, expectedState = null)
        server.start()
        try {
            val callbackUrl = "http://localhost:${server.boundPort}$CALLBACK_PATH"
            val authUrl = Uri.parse(AUTH_URL).buildUpon()
                .appendQueryParameter("callback_url", callbackUrl)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("_nc", System.currentTimeMillis().toString())
                .build()
            FileLogger.i(TAG, "OpenRouter 授权 URL: ${OAuthLogRedaction.url(authUrl.toString())}")
            onState(OAuthLoginState.AwaitingBrowser())
            OAuthBrowserLauncher.launch(context, authUrl)
            val code = server.awaitCode(LOGIN_TIMEOUT_MS)
            onState(OAuthLoginState.Completing)
            OAuthForegroundGate.awaitForeground()

            val response = http.postJson(
                KEYS_URL,
                JSONObject().apply {
                    put("code", code)
                    put("code_verifier", verifier)
                    put("code_challenge_method", "S256")
                },
                mapOf(
                    "HTTP-Referer" to "https://github.com/520huxiangli/Aharou",
                    "X-Title" to "Aharou"
                )
            )
            if (!response.isSuccess) {
                throw OAuthException(
                    OAuthErrorCode.PROVIDER_REJECTED,
                    "OpenRouter 换取 API Key 失败（HTTP ${response.statusCode}）：" +
                        OAuthLogRedaction.errorBody(response.body)
                )
            }
            val key = response.requireJson("OpenRouter 换取 API Key").optString("key", "")
            if (key.isEmpty()) {
                throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, "OpenRouter 响应缺少 key")
            }
            return OAuthCredential(
                accessToken = key,
                accountLabel = "OpenRouter",
                flow = kind.name
            )
        } finally {
            server.stop()
        }
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential =
        throw OAuthRefreshRejectedException("OpenRouter 使用永久 API Key，无需刷新")

    private companion object {
        const val TAG = "OpenRouterOAuth"
        const val AUTH_URL = "https://openrouter.ai/auth"
        const val KEYS_URL = "https://openrouter.ai/api/v1/auth/keys"
        const val CALLBACK_PORT = 3000
        val FALLBACK_PORTS = listOf(3001, 3002)
        const val CALLBACK_PATH = "/callback"
        const val LOGIN_TIMEOUT_MS = 10 * 60_000L
    }
}
