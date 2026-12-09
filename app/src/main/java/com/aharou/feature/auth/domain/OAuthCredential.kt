package com.aharou.feature.auth.domain

import org.json.JSONObject

/**
 * 一个供应商实例的 OAuth 凭据。整份以 JSON 形式经 KeystoreCipher 加密后写入
 * `ai_providers.oauth_credentials_cipher`，不落明文。
 *
 * [needsReauth] 是「刷新被服务端拒绝」的标记：旧凭据原样保留，只加这一个字段，
 * 用户重新登录或显式退出登录才会真正清掉。
 */
data class OAuthCredential(
    val accessToken: String,
    val refreshToken: String? = null,
    val idToken: String? = null,
    val tokenType: String? = null,
    /** 绝对过期时间（epoch millis）；0 表示服务端没给。 */
    val expiresAtMillis: Long = 0,
    val scope: String? = null,
    val accountId: String? = null,
    val planType: String? = null,
    /** 账号展示名（邮箱 / 用户名）；用于设置页与 oauth_account_label。 */
    val accountLabel: String? = null,
    /** 产生该凭据的登录方式，刷新时据此选回正确的 flow。 */
    val flow: String? = null,
    val extra: Map<String, String> = emptyMap(),
    val needsReauth: Boolean = false
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("access_token", accessToken)
        refreshToken?.let { obj.put("refresh_token", it) }
        idToken?.let { obj.put("id_token", it) }
        tokenType?.let { obj.put("token_type", it) }
        obj.put("expires_at", expiresAtMillis)
        scope?.let { obj.put("scope", it) }
        accountId?.let { obj.put("account_id", it) }
        planType?.let { obj.put("plan_type", it) }
        accountLabel?.let { obj.put("account_label", it) }
        flow?.let { obj.put("flow", it) }
        if (extra.isNotEmpty()) obj.put("extra", JSONObject(extra))
        obj.put("needs_reauth", needsReauth)
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String): OAuthCredential? {
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val access = obj.optString("access_token", "")
            if (access.isEmpty()) return null
            val extra = obj.optJSONObject("extra")?.let { map ->
                buildMap {
                    val keys = map.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        put(key, map.optString(key, ""))
                    }
                }
            }.orEmpty()
            return OAuthCredential(
                accessToken = access,
                refreshToken = obj.optString("refresh_token", "").takeIf { it.isNotEmpty() },
                idToken = obj.optString("id_token", "").takeIf { it.isNotEmpty() },
                tokenType = obj.optString("token_type", "").takeIf { it.isNotEmpty() },
                expiresAtMillis = obj.optLong("expires_at", 0),
                scope = obj.optString("scope", "").takeIf { it.isNotEmpty() },
                accountId = obj.optString("account_id", "").takeIf { it.isNotEmpty() },
                planType = obj.optString("plan_type", "").takeIf { it.isNotEmpty() },
                accountLabel = obj.optString("account_label", "").takeIf { it.isNotEmpty() },
                flow = obj.optString("flow", "").takeIf { it.isNotEmpty() },
                extra = extra,
                needsReauth = obj.optBoolean("needs_reauth", false)
            )
        }
    }
}
