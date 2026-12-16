package com.aharou.feature.auth.data.flow

import android.content.Context
import com.aharou.feature.auth.data.OAuthClientSecretStore
import com.aharou.feature.auth.data.OAuthHttp
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import com.aharou.feature.auth.domain.ProviderOAuthKind
import org.json.JSONObject

/**
 * GitHub Copilot 登录。流程参考 OpenMinis auth/CopilotOAuthManager.kt / CopilotDeviceFlow.kt（GPL-3.0）。
 *
 * 两段凭据分开存：
 * 1. GitHub 设备码换长期账号 token（`read:user`），保存在 extra["github_token"]；
 * 2. 账号 token 换 ~25 分钟的 Copilot 会话 token，作为 access_token 供聊天请求使用。
 * 会话 token 到期前由 token manager 触发 refresh，再次用账号 token 换新的会话 token。
 *
 * 聊天端点要求 VS Code 身份头，缺了会被服务端拒绝；编辑器版本集中在这里，失效时只改这一处。
 */
class GitHubCopilotOAuthFlow(
    context: Context,
    secrets: OAuthClientSecretStore,
    http: OAuthHttp
) : DeviceCodeFlow(context, secrets, http) {

    override val kind = ProviderOAuthKind.GITHUB_COPILOT
    override val deviceAuthorizationUrl = "https://github.com/login/device/code"
    override val tokenUrl = "https://github.com/login/oauth/access_token"
    override val clientId = "Iv1.b507a08c87ecfe98"
    override val scopes = "read:user"

    override fun requestHeaders(): Map<String, String> = mapOf("User-Agent" to USER_AGENT)

    override suspend fun credentialFromPoll(json: JSONObject): OAuthCredential? {
        val githubToken = json.optString("access_token", "")
        if (githubToken.isEmpty()) return null
        val session = exchangeSession(githubToken)
            ?: throw OAuthException(
                OAuthErrorCode.PROVIDER_REJECTED,
                "GitHub 账号没有可用的 Copilot 会话，请确认该账号已开通 Copilot"
            )
        return OAuthCredential(
            accessToken = session.token,
            expiresAtMillis = session.expiresAtEpochSeconds * 1000,
            accountLabel = githubLogin(githubToken) ?: "GitHub",
            flow = kind.name,
            extra = mapOf(EXTRA_GITHUB_TOKEN to githubToken)
        )
    }

    override suspend fun refresh(credential: OAuthCredential): OAuthCredential {
        val githubToken = credential.extra[EXTRA_GITHUB_TOKEN]
            ?: throw OAuthRefreshRejectedException("Copilot 账号 token 缺失，需要重新登录")
        val session = exchangeSession(githubToken)
            ?: throw OAuthRefreshRejectedException("GitHub 拒绝换取 Copilot 会话，需要重新登录")
        return credential.copy(
            accessToken = session.token,
            expiresAtMillis = session.expiresAtEpochSeconds * 1000,
            needsReauth = false
        )
    }

    override suspend fun extraHeaders(credential: OAuthCredential): Map<String, String> = mapOf(
        "Copilot-Integration-Id" to "vscode-chat",
        "Editor-Version" to EDITOR_VERSION,
        "Editor-Plugin-Version" to EDITOR_PLUGIN_VERSION,
        "User-Agent" to USER_AGENT,
        "Openai-Intent" to "conversation-panel",
        "X-GitHub-Api-Version" to API_VERSION
    )

    private data class SessionToken(val token: String, val expiresAtEpochSeconds: Long)

    private suspend fun exchangeSession(githubToken: String): SessionToken? {
        val response = http.getJson(
                COPILOT_TOKEN_URL,
                mapOf(
                    // 注意是 `token` 前缀，不是 Bearer；api.github.com 拒收 Bearer 账号 token。
                    "Authorization" to "token $githubToken",
                    "User-Agent" to USER_AGENT,
                    "Editor-Version" to EDITOR_VERSION,
                    "Editor-Plugin-Version" to EDITOR_PLUGIN_VERSION,
                    "X-GitHub-Api-Version" to API_VERSION
                )
            )
        if (response.statusCode == 401) return null
        if (!response.isSuccess) {
            throw OAuthException(OAuthErrorCode.PROVIDER_REJECTED, "Copilot HTTP ${response.statusCode}")
        }
        val json = response.requireJson("Copilot")
        val token = json.optString("token", "").takeIf { it.isNotBlank() && it != "null" }
            ?: throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, "Copilot: token")
        val expiresAt = json.optLong("expires_at", 0)
            .takeIf { it > 0 }
            ?: json.optLong("refresh_in", 0).takeIf { it > 0 }?.let { System.currentTimeMillis() / 1000 + it }
            ?: throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, "Copilot: expires_at")
        return SessionToken(token, expiresAt)
    }

    private suspend fun githubLogin(githubToken: String): String? {
        val response = runCatching {
            http.getJson(
                "https://api.github.com/user",
                mapOf(
                    "Authorization" to "token $githubToken",
                    "User-Agent" to USER_AGENT
                )
            )
        }.getOrNull() ?: return null
        if (!response.isSuccess) return null
        return response.jsonOrNull()?.optString("login", "")?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val EXTRA_GITHUB_TOKEN = "github_token"
        const val COPILOT_TOKEN_URL = "https://api.github.com/copilot_internal/v2/token"
        const val EDITOR_VERSION = "vscode/1.104.0"
        const val EDITOR_PLUGIN_VERSION = "copilot-chat/0.31.0"
        const val USER_AGENT = "GitHubCopilotChat/0.31.0"
        const val API_VERSION = "2025-04-01"
    }
}
