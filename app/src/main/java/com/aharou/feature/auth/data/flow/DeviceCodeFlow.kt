package com.aharou.feature.auth.data.flow

import android.content.Context
import android.net.Uri
import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.data.OAuthBrowserLauncher
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.data.OAuthForegroundGate
import com.aharou.feature.auth.data.OAuthLogRedaction
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import com.aharou.feature.auth.domain.OAuthLoginState
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * RFC 8628 设备码登录（Kimi / GitHub Copilot 共用）。
 *
 * 设备码申请一律 form-urlencoded（Kimi 用 JSON 会报 client_id is required）。
 * 轮询按 authorization_pending / slow_down / access_denied / expired_token 分类。
 */
abstract class DeviceCodeFlow(
    protected val context: Context,
    protected val secrets: OAuthClientSecretStore,
    protected val http: OAuthHttp
) : OAuthFlow {

    protected abstract val deviceAuthorizationUrl: String
    protected abstract val tokenUrl: String
    protected abstract val clientId: String
    protected open val scopes: String? = null

    protected open fun deviceAuthorizationParams(): Map<String, String> = buildMap {
        put("client_id", clientId)
        scopes?.takeIf { it.isNotBlank() }?.let { put("scope", it) }
    }

    protected open fun pollParams(deviceCode: String): Map<String, String> = mapOf(
        "client_id" to clientId,
        "device_code" to deviceCode,
        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"
    )

    protected open fun requestHeaders(): Map<String, String> = emptyMap()

    /** 一次轮询的响应：成功时返回凭据，失败返回 null。 */
    protected abstract suspend fun credentialFromPoll(json: JSONObject): OAuthCredential?

    override suspend fun login(onState: (OAuthLoginState) -> Unit): OAuthCredential {
        val authResponse = http.postForm(deviceAuthorizationUrl, deviceAuthorizationParams(), requestHeaders())
        if (!authResponse.isSuccess) {
            throw OAuthException(
                OAuthErrorCode.PROVIDER_REJECTED,
                "${kind.name} 设备码申请失败（HTTP ${authResponse.statusCode}）：" +
                    OAuthLogRedaction.errorBody(authResponse.body)
            )
        }
        val authJson = authResponse.requireJson("${kind.name} 设备码")
        val deviceCode = authJson.optString("device_code", "")
        val userCode = authJson.optString("user_code", "")
        val verificationUri = authJson.optString("verification_uri", "")
            .ifEmpty { authJson.optString("verification_url", "") }
        if (deviceCode.isEmpty() || userCode.isEmpty() || verificationUri.isEmpty()) {
            throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, "${kind.name} 设备码响应缺字段")
        }
        val verificationComplete = authJson.optString("verification_uri_complete", "")
            .ifEmpty { authJson.optString("verification_url_complete", "") }
            .ifEmpty { null }
        val expiresIn = authJson.optLong("expires_in", 0).takeIf { it > 0 } ?: 900L
        var interval = authJson.optLong("interval", 0).takeIf { it > 0 } ?: 5L
        val deadline = System.currentTimeMillis() + expiresIn * 1000

        onState(
            OAuthLoginState.AwaitingBrowser(
                userCode = userCode,
                verificationUri = verificationComplete ?: verificationUri,
                expiresAtMillis = deadline
            )
        )
        OAuthBrowserLauncher.launch(context, Uri.parse(verificationComplete ?: verificationUri))
        FileLogger.i(TAG, "${kind.name} 设备码已打开，user_code=${OAuthLogRedaction.secret(userCode)}")

        while (System.currentTimeMillis() < deadline) {
            delay(interval * 1000)
            // 浏览器启动与应用切后台不是同步的，每轮发请求前重新判断，并遵守设备码有效期。
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0 || kotlinx.coroutines.withTimeoutOrNull(remaining) {
                    OAuthForegroundGate.awaitForeground()
                } == null || System.currentTimeMillis() >= deadline) break
            val response = try {
                http.postForm(tokenUrl, pollParams(deviceCode), requestHeaders())
            } catch (e: OAuthException) {
                if (e.code != OAuthErrorCode.NETWORK) throw e
                interval += 5
                continue
            }
            if (response.statusCode == 429 || response.statusCode in 500..599) {
                interval += 5
                continue
            }
            val json = response.jsonOrNull() ?: continue
            // GitHub 的 device flow 对 pending / denied 也返回 HTTP 200 + error 字段，不能只看状态码。
            if (response.isSuccess && json.optString("error", "").isEmpty()) {
                val credential = credentialFromPoll(json)
                if (credential != null) return credential
                throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, "${kind.name} 轮询响应缺 token")
            }
            when (json.optString("error", "").lowercase()) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5
                "access_denied" -> throw OAuthException(
                    OAuthErrorCode.AUTHORIZATION_DENIED,
                    json.optString("error_description", "用户拒绝了授权")
                )
                "expired_token" -> throw OAuthException(OAuthErrorCode.EXPIRED, "设备码已过期")
                else -> throw OAuthException(
                    OAuthErrorCode.PROVIDER_REJECTED,
                    "${kind.name} 轮询失败（HTTP ${response.statusCode}）：" +
                        OAuthLogRedaction.errorBody(response.body)
                )
            }
        }
        throw OAuthException(OAuthErrorCode.EXPIRED, "设备码登录超时")
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
        val refreshToken = credential.refreshToken
            ?: throw OAuthRefreshRejectedException("${kind.name} 凭据没有 refresh token，需要重新登录")
        val response = http.postForm(
            tokenUrl,
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to refreshToken,
                "client_id" to clientId
            ),
            requestHeaders()
        )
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
        return credentialFromTokenResponse(
            response.requireJson("${kind.name} 刷新"),
            kind,
            previous = credential
        )
    }

    private companion object {
        const val TAG = "OAuthDeviceFlow"
    }
}
