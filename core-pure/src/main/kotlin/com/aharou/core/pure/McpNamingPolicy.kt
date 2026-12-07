package com.aharou.core.pure

import java.security.MessageDigest

/**
 * MCP server 与 function-calling 工具命名的纯逻辑校验与清洗。
 *
 * 放在 `core/pure` 以便在裸 JVM 上直接跑断言：
 * function-calling 工具名必须严格满足 ASCII `^[a-zA-Z0-9_-]{1,64}$`，
 * 中文等 Unicode 字母会直接被上游模型接口拒绝。
 */
private val MCP_SERVER_NAME_REGEX = Regex("[a-zA-Z0-9_-]+")
private const val MCP_TOOL_NAME_PREFIX = "mcp"
private const val MCP_MAX_TOOL_NAME_LENGTH = 64

/** 校验 MCP server 名称是否只含 ASCII 字母、数字、下划线与连字符。 */
fun isValidMcpServerName(name: String): Boolean = MCP_SERVER_NAME_REGEX.matches(name)

/**
 * 拼接命名空间名并清洗成 function-calling 合法字符（^[a-zA-Z0-9_-]{1,64}$）。
 * 超出 64 字符时截取前缀并追加 8 位 SHA-1 摘要保证唯一性。
 */
fun buildMcpNamespacedToolName(server: String, tool: String): String {
    val raw = "${MCP_TOOL_NAME_PREFIX}__${sanitizeMcpToken(server)}__${sanitizeMcpToken(tool)}"
    if (raw.length <= MCP_MAX_TOOL_NAME_LENGTH) return raw

    val hash = sha1Hex(raw).take(8)
    val suffix = "__$hash"
    return raw.take(MCP_MAX_TOOL_NAME_LENGTH - suffix.length).trimEnd('_', '-') + suffix
}

private fun sanitizeMcpToken(s: String): String = s.map {
    if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') it else '_'
}.joinToString("")

private fun sha1Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
