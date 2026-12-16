package com.aharou.feature.auth.domain

import com.aharou.feature.settings.domain.model.ProviderCredentialType
import kotlinx.coroutines.flow.StateFlow

/**
 * 设置页与 provider 装配层共同依赖的 OAuth 服务门面。
 *
 * UI 侧：用 [descriptors] 列出可登录方式，[observe] 看登录进度，[status] 决定「登录 / 重新登录 / 退出」。
 * 装配侧：provider 的 credentialType 为 oauth 时，用 [tokenSource] 拿请求级凭据。
 */
interface ProviderOAuthService {

    fun descriptors(): List<ProviderOAuthKind> = ProviderOAuthKind.values().toList()

    fun observe(providerId: String): StateFlow<OAuthLoginState>

    suspend fun status(providerId: String): OAuthStatus

    /** 发起登录；协程结束时流程已终结（成功 / 失败 / 取消），进度通过 [observe] 推送。 */
    suspend fun startLogin(providerId: String, kind: ProviderOAuthKind)

    fun cancelLogin(providerId: String)

    suspend fun switchCredentialType(providerId: String, type: ProviderCredentialType)

    /** 显式退出登录：清掉加密凭据并把凭据类型改回 api_key。 */
    suspend fun signOut(providerId: String)

    suspend fun tokenSource(providerId: String): OAuthTokenSource

    /** 该供应商当前凭据来自哪种登录方式；未登录为 null。 */
    suspend fun oauthKind(providerId: String): ProviderOAuthKind?

    /** Gemini / Antigravity 需要用户自备 client secret；未配置时登录会直接失败。 */
    fun clientSecretConfigured(kind: ProviderOAuthKind): Boolean

    fun setClientSecret(kind: ProviderOAuthKind, secret: String)

    fun clearClientSecret(kind: ProviderOAuthKind)
}
