package com.aharou.feature.auth.data

import android.content.Context
import com.aharou.core.security.KeystoreCipher
import com.aharou.feature.auth.domain.ProviderOAuthKind
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Google 系 OAuth 的 client secret 只能由用户自备（源码里的 GOCSPX-xxx 是占位符，不是可用凭据）。
 * 这里存的是 KeystoreCipher 加密后的值，明文不落盘、不进日志。
 *
 * 未配置时登录直接以 MISSING_CLIENT_SECRET 失败，绝不拿占位值去请求。
 */
@Singleton
class OAuthClientSecretStore @Inject constructor(
    @param:ApplicationContext context: Context
) {
    private companion object {
        const val PREFS = "oauth_client_secrets"
        const val KEY_PREFIX = "secret_"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(kind: ProviderOAuthKind): String? {
        val raw = prefs.getString(KEY_PREFIX + kind.name, null) ?: return null
        return KeystoreCipher.decryptStringOrNull(raw)?.takeIf { it.isNotBlank() }
    }

    fun has(kind: ProviderOAuthKind): Boolean = get(kind) != null

    fun set(kind: ProviderOAuthKind, secret: String) {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) {
            clear(kind)
            return
        }
        prefs.edit().putString(KEY_PREFIX + kind.name, KeystoreCipher.encryptString(trimmed)).apply()
    }

    fun clear(kind: ProviderOAuthKind) {
        prefs.edit().remove(KEY_PREFIX + kind.name).apply()
    }
}
