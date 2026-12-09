package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.ProviderOAuthKind
import org.json.JSONObject

/**
 * OpenAI Codex 登录。流程参考 OpenMinis auth/OpenAIOAuthManager.kt（GPL-3.0）。
 *
 * - token 端点收 JSON，回调端口 1455；
 * - 账号 id / 套餐在 id_token 的 `https://api.openai.com/auth` 命名空间里；
 * - 聊天必须走 Responses API，并带 `Chatgpt-Account-Id`。
 */
class OpenAICodexOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : LoopbackPkceFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.OPENAI_CODEX
    override val authUrl = "https://auth.openai.com/oauth/authorize"
    override val tokenUrl = "https://auth.openai.com/oauth/token"
    override val clientId = "app_EMoamEEZ73f0CkXaXp7hrann"
    override val callbackPort = 1455
    override val fallbackPorts = listOf(1456)
    override val redirectPath = "/auth/callback"
    override val scopes = "openid profile email offline_access"
    override val tokenBody = TokenBody.JSON

    override fun extraAuthParams(state: String, nonce: String): Map<String, String> = mapOf(
        "codex_cli_simplified_flow" to "true",
        "originator" to "codex_cli_rs",
        "id_token_add_organizations" to "true"
    )

    override fun credentialFromResponse(json: JSONObject): OAuthCredential =
        applyClaims(credentialFromTokenResponse(json, kind))

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential =
        applyClaims(super.refresh(credential))

    override suspend fun extraHeaders(credential: OAuthCredential): Map<String, String> =
        credential.accountId?.let { mapOf("Chatgpt-Account-Id" to it) }.orEmpty()

    override suspend fun accountLabel(credential: OAuthCredential): String? =
        claim(jwtClaims(credential.idToken), "email")
            ?: credential.accountLabel
            ?: credential.accountId

    private fun applyClaims(credential: OAuthCredential): OAuthCredential {
        val idClaims = jwtClaims(credential.idToken)
        val accessClaims = jwtClaims(credential.accessToken)
        val accountId = claim(idClaims, "chatgpt_account_id")
            ?: claim(accessClaims, "chatgpt_account_id")
        val planType = claim(idClaims, "chatgpt_plan_type")
            ?: claim(accessClaims, "chatgpt_plan_type")
        val email = claim(idClaims, "email") ?: claim(accessClaims, "email")
        if (accountId == null && planType == null && email == null) return credential
        return credential.copy(
            accountId = accountId ?: credential.accountId,
            planType = planType ?: credential.planType,
            accountLabel = credential.accountLabel ?: email ?: accountId
        )
    }
}
