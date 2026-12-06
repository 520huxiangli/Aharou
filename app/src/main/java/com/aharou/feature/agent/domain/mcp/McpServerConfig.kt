package com.aharou.feature.agent.domain.mcp

import com.aharou.core.pure.isValidMcpServerName
import kotlinx.serialization.Serializable

// 远程 HTTP（含 url）或本地 stdio（含 command）两种形态，由 isStdio 推断。
@Serializable
data class McpServerConfig(
    val name: String,
    val url: String? = null,
    // 远程传输形态："sse" 表示旧式 GET /sse + POST endpoint；null / "http" 走 Streamable HTTP。
    // 旧配置无此字段时按 null 读，与升级前行为一致。
    val transport: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val disabledTools: Set<String> = emptySet(),
    // 保活：开着就一直连着，不因空闲被回收；关着（默认）按空闲超时回收。
    // 旧配置无此字段时按 false 读，等价于原来的行为。
    val keepAlive: Boolean = false,
    // OAuth 授权配置（仅远程 HTTP 形态用）；为 null 表示该 server 不走 OAuth。旧配置无此块时保持 null。
    val oauth: McpOAuthConfig? = null,
    // 应用层加密：由配对自动协商写入，不是用户可配置项。
    // 为 true 时这条连接必须先握手成功、之后按加密收发；任一步失败即报错，不静默退回明文（否则中间人可随时剥加密）。
    // false / 旧配置保持现有明文行为。
    val encrypted: Boolean = false
) {
    val isStdio: Boolean get() = !command.isNullOrBlank()

    companion object {
        /**
         * 名称会拼进 function-calling 工具名（`mcp__{名称}__{工具名}`），只允许 ASCII 字母、数字、下划线与连字符；
         * 中文等其它 Unicode 字符不符合 provider 的工具命名规范。
         */
        fun isValidName(name: String): Boolean = isValidMcpServerName(name)
    }
}
