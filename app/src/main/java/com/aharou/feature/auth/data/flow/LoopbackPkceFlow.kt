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
import org.json.JSONObject

/**
 * 回环 + PKCE 的通用登录流程（Claude / OpenAI / Gemini / xAI / Antigravity 共用）。
 *
 * 流程参考 OpenMinis auth/OAuthManager.kt 与各 provider 的 OAuthManager（GPL-3.0）。
 */
abstract class LoopbackPkceFlow(
    protected val context: Context,
    protected val secrets: OAuthClientSecretStore,
    protected val http: OAuthHttp
) : OAuthFlow {

    protected abstract val authUrl: String
    protected abstract val tokenUrl: String
    protected abstract val clientId: String
    protected open val scopes: String? = null
    protected abstract val callbackPort: Int
    protected open val fallbackPorts: List<Int> = emptyList()
    protected abstract val redirectPath: String

    /** xAI 注册的是 127.0.0.1，其余都是 localhost。 */
    protected open val redirectHost: String = "localhost"
    protected open val pkceByteLength: Int = 64
    protected open val useHexPkce: Boolean = false
    protected open val tokenBody: TokenBody = TokenBody.FORM
    protected open val includeStateInTokenRequest: Boolean = false
    protected open val echoChallengeInTokenRequest: Boolean = false

    /**
     * token / refresh 请求附带的头。默认没有；Claude 需要一份客户端指纹，
     * 否则 Cloudflare 会把 token 请求当非官方客户端拦截（返回 HTML 验证页而不是 JSON）。
     */
    protected open val tokenHeaders: Map<String, String> = emptyMap()

    /** Google 两家必须配用户自备的 client secret；其余流程没有 secret。 */
    protected open val requiresClientSecret: Boolean = false

    protected open val clientSecret: String?
        get() = if (requiresClientSecret) secrets.get(kind) else null

    protected fun requireClientSecret(): String {
        if (!requiresClientSecret) return ""
        return clientSecret ?: throw OAuthException(
            OAuthErrorCode.MISSING_CLIENT_SECRET,
            "未配置 ${kind.name} 的 Google client secret，请先在设置中填写后再登录"
        )
    }

    /** 额外的授权参数（如 Google 的 access_type=offline、xAI 的 nonce/plan）。 */
    protected open fun extraAuthParams(state: String, nonce: String): Map<String, String> = emptyMap()

    /** 登录成功后从 token 响应里解析账号信息（如 OpenAI 的 account id）。 */
    protected open fun credentialFromResponse(json: JSONObject): OAuthCredential =
        credentialFromTokenResponse(json, kind)

    override suspend fun login(onState: (OAuthLoginState) -> Unit): OAuthCredential {
        val secret = requireClientSecret()
        val (verifier, challenge) = pkcePair(pkceByteLength, useHexPkce)
        val state = newState()
        val nonce = newState()
        val server = OAuthLoopbackServer(callbackPort, fallbackPorts, redirectPath, state)
        server.start()
        val redirectUri = "http://$redirectHost:${server.boundPort}$redirectPath"
        try {
            val url = buildAuthorizationUrl(redirectUri, challenge, state, nonce)
            FileLogger.i(TAG, "${kind.name} 授权 URL: ${OAuthLogRedaction.url(url)}")
            onState(OAuthLoginState.AwaitingBrowser())
            OAuthBrowserLauncher.launch(context, Uri.parse(url))
            val code = server.awaitCode(LOGIN_TIMEOUT_MS)
            FileLogger.i(TAG, "${kind.name} 收到回调 code=${OAuthLogRedaction.secret(code)}")
            onState(OAuthLoginState.Completing)
            OAuthForegroundGate.awaitForeground()
            val json = exchange(
                code = code,
                redirectUri = redirectUri,
                verifier = verifier,
                challenge = challenge,
                state = state,
                secret = secret
            )
            return credentialFromResponse(json)
        } finally {
            server.stop()
        }
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
        val refreshToken = credential.refreshToken
            ?: throw OAuthRefreshRejectedException("${kind.name} 凭据没有 refresh token，需要重新登录")
        val secret = requireClientSecret()
        val params = mutableMapOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to clientId
        )
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val response = when (tokenBody) {
            TokenBody.FORM -> http.postForm(tokenUrl, params, tokenHeaders)
            TokenBody.JSON -> http.postJson(tokenUrl, params, tokenHeaders)
        }
        if (!response.isSuccess) {
            val detail = OAuthLogRedaction.errorBody(response.body)
            if (isRefreshRejection(response.statusCode, response.body)) {
                throw OAuthRefreshRejectedException("刷新被拒（HTTP ${response.statusCode}）：$detail")
            }
            throw OAuthException(
                OAuthErrorCode.PROVIDER_REJECTED,
                "刷新失败（HTTP ${response.statusCode}）：$detail"
            )
        }
        val json = response.requireJson("${kind.name} 刷新")
        return credentialFromTokenResponse(json, kind, previous = credential)
    }

    private fun buildAuthorizationUrl(
        redirectUri: String,
        challenge: String,
        state: String,
        nonce: String
    ): String {
        val params = linkedMapOf(
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state
        )
        scopes?.takeIf { it.isNotBlank() }?.let { params["scope"] = it }
        params.putAll(extraAuthParams(state, nonce))
        return authUrl + "?" + params.entries.joinToString("&") { (k, v) ->
            "${Uri.encode(k)}=${Uri.encode(v)}"
        }
    }

    private suspend fun exchange(
        code: String,
        redirectUri: String,
        verifier: String,
        challenge: String,
        state: String,
        secret: String
    ): JSONObject {
        val params = mutableMapOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "client_id" to clientId,
            "code_verifier" to verifier
        )
        if (includeStateInTokenRequest) params["state"] = state
        if (echoChallengeInTokenRequest) {
            params["code_challenge"] = challenge
            params["code_challenge_method"] = "S256"
        }
        if (secret.isNotEmpty()) params["client_secret"] = secret
        val response = when (tokenBody) {
            TokenBody.FORM -> http.postForm(tokenUrl, params, tokenHeaders)
            TokenBody.JSON -> http.postJson(tokenUrl, params, tokenHeaders)
        }
        if (!response.isSuccess) {
            val detail = OAuthLogRedaction.errorBody(response.body)
            throw OAuthException(
                OAuthErrorCode.PROVIDER_REJECTED,
                "${kind.name} 换取 token 失败（HTTP ${response.statusCode}）：$detail"
            )
        }
        return response.requireJson("${kind.name} 换取 token")
    }

    private companion object {
        const val TAG = "OAuthFlow"
        const val LOGIN_TIMEOUT_MS = 10 * 60_000L
    }
}
