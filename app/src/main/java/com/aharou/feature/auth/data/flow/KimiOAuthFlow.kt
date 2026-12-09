package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind
import org.json.JSONObject

/**
 * Kimi Code 设备码登录。流程参考 OpenMinis auth/KimiOAuthManager.kt / KimiDeviceFlow.kt（GPL-3.0）。
 *
 * Kimi 拒绝任何显式 scope（invalid_scope），因此申请设备码与轮询都不带 scope。
 */
class KimiOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : DeviceCodeFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.KIMI
    override val deviceAuthorizationUrl = "https://auth.kimi.com/api/oauth/device_authorization"
    override val tokenUrl = "https://auth.kimi.com/api/oauth/token"
    override val clientId = "17e5f671-d194-4dfb-9706-5516cb48c098"

    /** 服务端明确拒绝显式 scope。 */
    override val scopes: String? = null

    override fun deviceAuthorizationParams(): Map<String, String> = mapOf("client_id" to clientId)

    override suspend fun credentialFromPoll(json: JSONObject): OAuthCredential? =
        runCatching {
            credentialFromTokenResponse(json, kind, accountLabel = "Kimi")
        }.getOrNull()
}
