package com.aharou.feature.auth.data.flow

import com.aharou.feature.auth.domain.OAuthCredential
import com.aharou.feature.auth.domain.OAuthLoginState
import com.aharou.feature.auth.domain.ProviderOAuthKind
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

/**
 * 一次供应商登录 / 刷新流程。实例是「一次登录」的，内部可以保存 PKCE verifier 等临时状态。
 * 流程参考 OpenMinis auth/（GPL-3.0）。
 */
interface OAuthFlow {
    val kind: ProviderOAuthKind

    suspend fun login(onState: (OAuthLoginState) -> Unit): OAuthCredential

    suspend fun refresh(credential: OAuthCredential): OAuthCredential

    /** 该凭据在聊天请求上要额外带的头。 */
    suspend fun extraHeaders(credential: OAuthCredential): Map<String, String> = emptyMap()

    /** 登录后解析账号展示名；取不到返回 null。 */
    suspend fun accountLabel(credential: OAuthCredential): String? = credential.accountLabel
}

/** 服务端明确说「这个 refresh token 不可用了」：保留凭据并标 needsReauth。 */
class OAuthRefreshRejectedException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class TokenBody { FORM, JSON }

internal fun pkcePair(byteLength: Int, hex: Boolean = false): Pair<String, String> {
    val bytes = ByteArray(byteLength)
    SecureRandom().nextBytes(bytes)
    val verifier = if (hex) {
        bytes.joinToString("") { "%02x".format(it) }
    } else {
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
    val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
    )
    return verifier to challenge
}

internal fun newState(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** 解析 JWT 的 payload（不验签，只读展示用 claims）。 */
internal fun jwtClaims(token: String?): JSONObject? {
    if (token.isNullOrBlank()) return null
    val parts = token.split(".")
    if (parts.size < 2) return null
    return runCatching {
        JSONObject(String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8))
    }.getOrNull()
}

/** OpenAI 的账号 claim 在命名空间对象里，顶层是旧格式的兜底。 */
internal fun claim(claims: JSONObject?, name: String): String? {
    if (claims == null) return null
    val auth = claims.optJSONObject("https://api.openai.com/auth")
    return auth?.optString(name)?.takeIf { it.isNotEmpty() }
        ?: claims.optString(name).takeIf { it.isNotEmpty() }
}

internal fun isRefreshRejection(status: Int, body: String?): Boolean {
    if (status == 400 || status == 401 || status == 403) return true
    val error = runCatching { JSONObject(body.orEmpty()).optString("error", "") }
        .getOrDefault("").lowercase()
    return error in setOf(
        "invalid_grant", "invalid_token", "invalid_request",
        "unauthorized_client", "refresh_token_reused"
    )
}

/**
 * 从 token 端点响应构造凭据：
 * - 刷新时服务端可能不回 refresh_token / id_token，沿用旧值；
 * - `expires_in` 换算成绝对过期时间；
 * - [extra] 覆盖旧 extra，[accountLabel] 为空时沿用旧值。
 */
internal fun credentialFromTokenResponse(
    json: JSONObject,
    flow: ProviderOAuthKind,
    previous: OAuthCredential? = null,
    extra: Map<String, String> = previous?.extra.orEmpty(),
    accountLabel: String? = previous?.accountLabel,
    expiresAtMillis: Long? = null
): OAuthCredential {
    val access = json.optString("access_token", "")
    if (access.isEmpty()) {
        throw com.aharou.feature.auth.domain.OAuthException(
            com.aharou.feature.auth.domain.OAuthErrorCode.INVALID_RESPONSE,
            "token 响应缺少 access_token"
        )
    }
    val expiresIn = json.optLong("expires_in", 0)
    val resolvedExpiry = expiresAtMillis
        ?: if (expiresIn > 0) System.currentTimeMillis() + expiresIn * 1000 else previous?.expiresAtMillis ?: 0
    return OAuthCredential(
        accessToken = access,
        refreshToken = json.optString("refresh_token", "").takeIf { it.isNotEmpty() }
            ?: previous?.refreshToken,
        idToken = json.optString("id_token", "").takeIf { it.isNotEmpty() }
            ?: previous?.idToken,
        tokenType = json.optString("token_type", "").takeIf { it.isNotEmpty() }
            ?: previous?.tokenType,
        expiresAtMillis = resolvedExpiry,
        scope = json.optString("scope", "").takeIf { it.isNotEmpty() } ?: previous?.scope,
        accountId = json.optString("account_id", "").takeIf { it.isNotEmpty() }
            ?: previous?.accountId,
        planType = json.optString("plan_type", "").takeIf { it.isNotEmpty() }
            ?: previous?.planType,
        accountLabel = accountLabel,
        flow = flow.name,
        extra = extra,
        needsReauth = false
    )
}
