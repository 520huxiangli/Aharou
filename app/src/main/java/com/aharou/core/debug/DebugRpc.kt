package com.aharou.core.debug

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 会话列表里暴露给调试客户端的最小字段集（不含消息正文，避免一调就把长会话全读上堆）。 */
data class DebugSessionInfo(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val model: String? = null,
)

/** 会话来源：由接入方从 ChatSessionDao 提供，core 不反向依赖 feature 层。 */
fun interface DebugSessionSource {
    fun listSessions(limit: Int): List<DebugSessionInfo>
}

/** 日志来源：通常读 [DebugLogs] 的当日日志文件尾部。 */
fun interface DebugLogSource {
    fun readTail(maxLines: Int): String
}

/**
 * 鉴权判定，单独拿出来便于单测。
 *
 * 回环连接（`adb forward` 之后的本机回环）免 token——这是开发机实际使用的通道，不设门槛才能即开即调；
 * 非回环（局域网）连接必须带启动时随机生成的 token。比较用 [MessageDigest.isEqual]，避免按字节短路
 * 泄漏 token 前缀。
 */
object DebugAuth {
    fun isAuthorized(loopback: Boolean, providedToken: String?, expectedToken: String): Boolean {
        if (loopback) return true
        if (expectedToken.isEmpty() || providedToken.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            providedToken.toByteArray(Charsets.UTF_8),
            expectedToken.toByteArray(Charsets.UTF_8),
        )
    }
}

/**
 * 最小 JSON-RPC 2.0 分发器：一行一个请求、一行一个响应（换行分隔，不是 HTTP）。
 *
 * 只提供只读方法：`ping` / `list_sessions` / `get_log_tail`。没有写操作，也没有文件系统任意读——
 * 这是调试口的边界，别在这里加「执行命令」「读任意文件」之类的方法。
 */
class DebugRpcDispatcher(
    private val sessions: DebugSessionSource,
    private val logs: DebugLogSource,
    private val token: String,
    private val port: Int,
) {

    private val json = Json { ignoreUnknownKeys = true }

    private val isoFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
        .withZone(ZoneId.of("UTC"))

    /**
     * @param line 客户端发来的一行原始文本
     * @param loopback 该连接是否来自回环地址
     * @return 一行响应；解析不出来时也会返回错误对象，不会抛异常给 socket 线程
     */
    fun handle(line: String, loopback: Boolean): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return errorResponse(JsonNull, CODE_PARSE_ERROR, "空请求")
        val request = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
            ?: return errorResponse(JsonNull, CODE_PARSE_ERROR, "JSON 解析失败")
        val id = request["id"] ?: JsonNull
        val method = (request["method"] as? JsonPrimitive)?.content
        if (method.isNullOrBlank()) return errorResponse(id, CODE_INVALID_REQUEST, "缺少 method")
        val params = request["params"] as? JsonObject

        if (!DebugAuth.isAuthorized(loopback, providedToken(request, params), token)) {
            return errorResponse(id, CODE_UNAUTHORIZED, "unauthorized：非回环连接需在 params.token 里带上调试令牌")
        }

        return when (method) {
            "ping" -> runCatching {
                resultResponse(
                    id,
                    buildJsonObject {
                        put("pong", true)
                        put("time", isoFormat.format(Instant.now()))
                        put("port", port)
                        put("protocol", PROTOCOL_VERSION)
                    },
                )
            }.getOrElse { errorResponse(id, CODE_INTERNAL_ERROR, it.javaClass.simpleName) }

            "list_sessions" -> runCatching {
                val limit = intParam(params, "limit", DEFAULT_SESSION_LIMIT, 1, MAX_SESSION_LIMIT)
                val query = stringParam(params, "query")
                val rows = sessions.listSessions(limit)
                    .filter { query.isNullOrBlank() || it.title.contains(query, ignoreCase = true) || it.id.contains(query) }
                resultResponse(
                    id,
                    buildJsonObject {
                        put("count", rows.size)
                        put("sessions", buildJsonArray {
                            rows.forEach { session ->
                                add(buildJsonObject {
                                    put("id", session.id)
                                    put("title", session.title)
                                    put("updatedAt", session.updatedAt)
                                    session.model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
                                })
                            }
                        })
                    },
                )
            }.getOrElse { errorResponse(id, CODE_INTERNAL_ERROR, it.javaClass.simpleName) }

            "get_log_tail" -> runCatching {
                val lines = intParam(params, "lines", DEFAULT_LOG_LINES, 1, MAX_LOG_LINES)
                val text = logs.readTail(lines)
                resultResponse(
                    id,
                    buildJsonObject {
                        put("lines", lines)
                        put("charCount", text.length)
                        put("text", text)
                    },
                )
            }.getOrElse { errorResponse(id, CODE_INTERNAL_ERROR, it.javaClass.simpleName) }

            else -> errorResponse(id, CODE_METHOD_NOT_FOUND, "未知方法：$method")
        }
    }

    private fun providedToken(request: JsonObject, params: JsonObject?): String? {
        (request["token"] as? JsonPrimitive)?.contentOrNull()?.let { return it }
        return (params?.get("token") as? JsonPrimitive)?.contentOrNull()
    }

    private fun intParam(params: JsonObject?, name: String, default: Int, min: Int, max: Int): Int {
        val raw = (params?.get(name) as? JsonPrimitive)?.contentOrNull()?.toIntOrNull() ?: return default
        return raw.coerceIn(min, max)
    }

    private fun stringParam(params: JsonObject?, name: String): String? =
        (params?.get(name) as? JsonPrimitive)?.contentOrNull()?.takeIf { it.isNotBlank() }

    private fun JsonPrimitive.contentOrNull(): String? = content.takeIf { isString || it != "null" }

    private fun resultResponse(id: JsonElement, result: JsonElement): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }.toString()

    private fun errorResponse(id: JsonElement, code: Int, message: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("error", buildJsonObject {
            put("code", code)
            put("message", message)
        })
    }.toString()

    companion object {
        const val PROTOCOL_VERSION = 1
        const val DEFAULT_SESSION_LIMIT = 50
        const val MAX_SESSION_LIMIT = 200
        const val DEFAULT_LOG_LINES = 200
        const val MAX_LOG_LINES = 2000

        const val CODE_PARSE_ERROR = -32700
        const val CODE_INVALID_REQUEST = -32600
        const val CODE_METHOD_NOT_FOUND = -32601
        const val CODE_UNAUTHORIZED = -32001
        const val CODE_INTERNAL_ERROR = -32603
    }
}
