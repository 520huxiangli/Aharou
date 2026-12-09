package com.aharou.feature.auth.data

/**
 * Claude Code 客户端指纹。
 *
 * Anthropic 的 OAuth token 端点会被 Cloudflare 按「是否像官方客户端」评分：
 * 只有聊天请求带指纹、token 请求裸奔时，登录与静默刷新会拿到 403 + HTML 验证页，
 * 而不是 JSON。所以聊天（AnthropicAdapter）与 OAuth（ClaudeOAuthFlow）必须用同一份身份。
 *
 * 值不是随便填的：User-Agent 的版本号被后端当门禁（低于某个版本会直接拒绝新模型），
 * X-Stainless-* 描述的是 TypeScript SDK 与 Node 运行时，各自按自己的节奏变化。
 * 不要凭感觉升版本——升错了会把能用的指纹弄坏。要改先确认线上客户端实际发的值。
 *
 * 刻意不含 `anthropic-beta`：它描述的是消息 API 能力（缓存、交错思考等），
 * 在 token 请求上没有意义，真实客户端也不发；聊天链路按各自需要单独合并。
 */
object ClaudeCliFingerprint {

    /** 与 providers.json 里 claude-code 预设的 User-Agent 保持一致，避免同一身份两套写法。 */
    const val USER_AGENT = "claude-cli/2.1.301 (external, sdk-cli)"

    val HEADERS: Map<String, String> = linkedMapOf(
        "User-Agent" to USER_AGENT,
        "X-Stainless-Lang" to "js",
        "X-Stainless-Package-Version" to "0.106.0",
        "X-Stainless-OS" to "Linux",
        "X-Stainless-Arch" to "arm64",
        "X-Stainless-Runtime" to "node",
        "X-Stainless-Runtime-Version" to "v24.18.0",
        "X-Stainless-Retry-Count" to "0",
        "X-Stainless-Timeout" to "600",
        "X-App" to "cli",
        "Anthropic-Dangerous-Direct-Browser-Access" to "true",
    )

    /** 只补用户没显式配置的头；显式配置优先（用户可能自建中转站要求别的值）。 */
    fun mergeInto(existing: Map<String, String>): Map<String, String> {
        val lowerNames = existing.keys.mapTo(HashSet()) { it.lowercase() }
        val out = LinkedHashMap(existing)
        HEADERS.forEach { (name, value) ->
            if (name.lowercase() !in lowerNames) out[name] = value
        }
        return out
    }
}
