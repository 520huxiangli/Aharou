package com.aharou.feature.auth.data

import com.aharou.core.security.KeystoreCipher
import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import com.aharou.feature.auth.domain.ProviderOAuthKind
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OAuth 凭据的持久化：加密后写入 `ai_providers.oauth_credentials_cipher`，账号标签写
 * `oauth_account_label`，凭据类型写 `oauth`。全部经仓库整行保存，避免直接改库。
 */
@Singleton
class ProviderOAuthCredentialStore @Inject constructor(
    private val repository: AIProviderRepository
) {
    private companion object {
        const val TAG = "ProviderOAuthStore"
    }

    suspend fun load(providerId: String): OAuthCredential? {
        val config = repository.getProviderById(providerId) ?: return null
        if (config.credentialType != ProviderCredentialType.OAUTH) return null
        val raw = config.oauthCredentialsCipher
        if (raw.isEmpty()) return null
        val json = KeystoreCipher.decryptStringOrNull(raw)
        if (json == null) {
            FileLogger.w(TAG, "OAuth 凭据解密失败 provider=$providerId")
            return null
        }
        return OAuthCredential.fromJson(json)
    }

    suspend fun save(providerId: String, credential: OAuthCredential) {
        val exists = repository.getProviderById(providerId) != null
        if (!exists) throw OAuthException(OAuthErrorCode.INTERNAL, "供应商 $providerId 不存在")
        repository.updateOAuthCredential(
            id = providerId,
            credentialType = ProviderCredentialType.OAUTH,
            credentialsCipher = KeystoreCipher.encryptString(credential.toJson()),
            accountLabel = credential.accountLabel.orEmpty()
        )
    }

    /**
     * 刷新被拒：保留旧凭据，只写回 needs_reauth 标记。
     * 写之前确认存储里的 refresh token 仍是本次被拒的那个——并发刷新已经把 token 换掉时，
     * 这次拒绝属于旧请求，不能给新凭据打上「需重新登录」。
     */
    suspend fun markNeedsReauth(providerId: String, staleRefreshToken: String?) {
        val current = load(providerId) ?: return
        if (staleRefreshToken != null && current.refreshToken != staleRefreshToken) {
            FileLogger.i(TAG, "旧的刷新拒绝已过期，忽略标记 provider=$providerId")
            return
        }
        save(providerId, current.copy(needsReauth = true))
        FileLogger.w(TAG, "刷新被拒，凭据保留并标记需要重新登录 provider=$providerId")
    }

    /** 显式退出登录：清空 OAuth 三列，凭据类型回到 api_key。 */
    suspend fun clear(providerId: String) {
        repository.updateOAuthCredential(
            id = providerId,
            credentialType = ProviderCredentialType.API_KEY,
            credentialsCipher = "",
            accountLabel = ""
        )
        FileLogger.i(TAG, "已退出 OAuth 登录 provider=$providerId")
    }

    suspend fun kind(providerId: String): ProviderOAuthKind? {
        val flow = load(providerId)?.flow ?: return null
        return runCatching { ProviderOAuthKind.valueOf(flow) }.getOrNull()
    }
}
