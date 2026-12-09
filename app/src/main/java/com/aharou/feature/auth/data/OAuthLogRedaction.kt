package com.aharou.feature.auth.data

/**
 * OAuth 日志脱敏。日志文件会随问题反馈导出，authorization code、PKCE verifier、state、
 * device_code、access/refresh/id token、client_secret 的值一律不得原样落盘。
 *
 * 纯 Kotlin，可在 JVM 单测里直接验证。
 */
object OAuthLogRedaction {

    private val SECRET_PARAMS = listOf(
        "code", "state", "code_verifier", "code_challenge",
        "access_token", "refresh_token", "id_token", "token",
        "key", "api_key", "client_secret", "user_code", "device_code"
    )

    private val PARAM_REGEX = Regex(
        "(?<=[?&#])(" + SECRET_PARAMS.joinToString("|") { Regex.escape(it) } + ")=([^&#\\s]*)"
    )

    private val SECRET_JSON = Regex(
        "(\"(?:access_token|refresh_token|id_token|token|code|code_verifier|state|client_secret|api_key|key|device_code|user_code)\"\\s*:\\s*)\"((?:[^\"\\\\]|\\\\.)*)\""
    )

    private const val MIN_LEN_FOR_PREFIX = 8

    fun secret(value: String?): String {
        if (value == null) return "<null>"
        if (value.length < MIN_LEN_FOR_PREFIX) return "<len=${value.length}>"
        return "<len=${value.length} prefix=${value.take(4)}…>"
    }

    fun jsonBody(body: String?): String {
        if (body == null) return "<null>"
        return SECRET_JSON.replace(body) { m -> "${m.groupValues[1]}\"<len=${m.groupValues[2].length}>\"" }
    }

    fun url(url: String?): String {
        if (url == null) return "<null>"
        return PARAM_REGEX.replace(url) { m -> "${m.groupValues[1]}=${secret(m.groupValues[2])}" }
    }

    /** 服务端错误体：截断 + 脱敏，避免把回显的请求凭据写进日志。 */
    fun errorBody(body: String?, maxLen: Int = 300): String {
        if (body == null) return "<null>"
        val masked = jsonBody(body)
        return if (masked.length <= maxLen) masked else masked.take(maxLen) + "…(${masked.length} chars)"
    }
}
