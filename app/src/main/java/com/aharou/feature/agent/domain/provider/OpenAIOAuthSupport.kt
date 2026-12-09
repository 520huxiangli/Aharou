package com.aharou.feature.agent.domain.provider

/**
 * OpenAI 系的 OAuth 鉴权辅助。
 *
 * 拆出 OpenAIAdapter 才不越过单文件 1000 行上限；行为与原来内联的写法一致。
 */
internal suspend fun AIProvider.openAIAuthorizationHeader(): String? =
    oauthAccessToken()?.let { "Bearer $it" } ?: bearerTokenOrNull(apiKey)

internal suspend fun AIProvider.openAIRequestHeaders(base: Map<String, String>): Map<String, String> =
    base + oauthExtraHeaders()

/** Codex CLI 的客户端标识：部分中转站按客户端类型计费，只认带 Codex 痕迹的请求。 */
internal object CodexClientHeaders {

    fun clientMetadata(
        sessionId: String,
        installationId: String,
        turnId: String,
        model: String
    ): Map<String, String> = mapOf(
        "turn_id" to turnId,
        "x-codex-turn-metadata" to turnMetadata(sessionId, installationId, turnId, model),
        "thread_id" to sessionId,
        "root_turn_id" to turnId,
        "session_id" to sessionId,
        "x-codex-installation-id" to installationId,
        "x-codex-window-id" to "$sessionId:0"
    )

    fun headers(sessionId: String, turnId: String, model: String): Map<String, String> = mapOf(
        "session-id" to sessionId,
        "thread-id" to sessionId,
        "x-client-request-id" to sessionId,
        "x-codex-window-id" to "$sessionId:0",
        "x-codex-turn-metadata" to turnMetadata(sessionId, sessionId, turnId, model),
        "x-codex-beta-features" to "remote_compaction_v2"
    )

    /** 值都是 UUID / 常量，手拼即可（不必为一段 20 字段的 JSON 引序列化器）。 */
    private fun turnMetadata(
        sessionId: String,
        installationId: String,
        turnId: String,
        model: String
    ): String = buildString {
        append("{")
        append("\"installation_id\":\"").append(installationId).append("\",")
        append("\"session_id\":\"").append(sessionId).append("\",")
        append("\"thread_id\":\"").append(sessionId).append("\",")
        append("\"turn_id\":\"").append(turnId).append("\",")
        append("\"window_id\":\"").append(sessionId).append(":0\",")
        append("\"window_number\":0,")
        append("\"request_kind\":\"turn\",")
        append("\"turn_trigger\":\"exec\",")
        append("\"model\":\"").append(model).append("\"}")
    }
}
