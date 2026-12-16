package com.aharou.feature.auth.data

import com.aharou.core.util.FileLogger
import com.aharou.feature.auth.domain.OAuthErrorCode
import com.aharou.feature.auth.domain.OAuthException
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 本地回环回调服务器：监听 127.0.0.1，收到 OAuth redirect 后把 code / 错误交回调用方。
 *
 * 只认 [redirectPath]（其余路径答 404，不影响登录）；浏览器拿到的是可关闭的简单 HTML。
 * 端口被占时按 [fallbackPorts] 顺序重试，最终绑定端口通过 [boundPort] 暴露给 redirect_uri。
 */
class OAuthLoopbackServer(
    private val port: Int,
    private val fallbackPorts: List<Int>,
    private val redirectPath: String,
    private val expectedState: String?
) {
    private companion object {
        const val TAG = "OAuthCallback"
    }

    private var serverSocket: ServerSocket? = null

    /** 实际绑定端口（可能来自备用端口）。 */
    var boundPort: Int = port
        private set

    fun start() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val ports = (listOf(port) + fallbackPorts).distinct()
        for (candidate in ports) {
            if (candidate !in 1..65535) continue
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(loopback, candidate))
                serverSocket = socket
                boundPort = candidate
                FileLogger.i(TAG, "回调服务器监听 127.0.0.1:$candidate$redirectPath")
                return
            } catch (e: Exception) {
                FileLogger.w(TAG, "端口 $candidate 绑定失败：${e.javaClass.simpleName}")
            }
        }
        throw OAuthException(
            OAuthErrorCode.PORT_UNAVAILABLE,
            "本地回调端口被占用（尝试过 ${ports.joinToString()}）"
        )
    }

    suspend fun awaitCode(timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val server = serverSocket
            ?: throw OAuthException(OAuthErrorCode.INTERNAL, "回调服务器尚未启动")
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                coroutineContext.ensureActive()
                server.soTimeout = 1_000
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                socket.use { client ->
                    // 浏览器可能先预连一个空 socket，不能让它占住唯一的回调读取循环。
                    val requestLine = try {
                        client.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(1L, 1_000L).toInt()
                        BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8)).readLine()
                    } catch (_: java.io.IOException) {
                        null
                    } ?: return@use
                    coroutineContext.ensureActive()
                    val result = parse(requestLine)
                    when (result) {
                        is CallbackResult.Code -> {
                            respond(client, 200, successPage())
                            return@withContext result.code
                        }
                        is CallbackResult.Denied -> {
                            respond(client, 400, errorPage(result.error))
                            throw OAuthException(
                                OAuthErrorCode.AUTHORIZATION_DENIED,
                                result.description.ifBlank { result.error }
                            )
                        }
                        is CallbackResult.Invalid -> {
                            respond(client, 400, errorPage(result.reason))
                            throw OAuthException(OAuthErrorCode.INVALID_RESPONSE, result.reason)
                        }
                        CallbackResult.Other -> respond(client, 404, "<html><body>Not Found</body></html>")
                    }
                }
            }
            throw OAuthException(OAuthErrorCode.EXPIRED, "等待授权回调超时")
        } catch (e: SocketException) {
            throw OAuthException(OAuthErrorCode.CANCELLED, "登录已取消", e)
        } finally {
            stop()
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private sealed interface CallbackResult {
        data class Code(val code: String) : CallbackResult
        data class Denied(val error: String, val description: String) : CallbackResult
        data class Invalid(val reason: String) : CallbackResult
        data object Other : CallbackResult
    }

    private fun parse(requestLine: String): CallbackResult {
        val parts = requestLine.split(" ")
        if (parts.size < 2) return CallbackResult.Other
        val target = parts[1]
        val params = try {
            val uri = URI("http://127.0.0.1$target")
            if (uri.path != redirectPath) return CallbackResult.Other
            uri.rawQuery?.split("&")?.filter { it.isNotEmpty() }?.associate { pair ->
                val kv = pair.split("=", limit = 2)
                decode(kv[0]) to (if (kv.size > 1) decode(kv[1]) else "")
            }.orEmpty()
        } catch (_: Exception) {
            return CallbackResult.Other
        }
        val code = params["code"]
        if (!code.isNullOrEmpty()) {
            if (expectedState != null && params["state"] != expectedState) {
                return CallbackResult.Invalid("state 不匹配，已拒绝本次回调")
            }
            return CallbackResult.Code(code)
        }
        val error = params["error"]
        if (!error.isNullOrEmpty()) {
            return CallbackResult.Denied(error, params["error_description"].orEmpty())
        }
        return CallbackResult.Other
    }

    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")

    private fun respond(client: java.net.Socket, status: Int, html: String) {
        val reason = if (status == 200) "OK" else "Bad Request"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        runCatching {
            client.getOutputStream().write(header.toByteArray(Charsets.US_ASCII))
            client.getOutputStream().write(bytes)
            client.getOutputStream().flush()
        }
    }

    private fun successPage(): String =
        "<html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head>" +
            "<body style=\"font-family:sans-serif;text-align:center;padding:24px\">" +
            "<h1>Authorization received</h1><p>Return to Aharou to finish signing in.</p>" +
            "<script>window.close()</script></body></html>"

    private fun errorPage(error: String): String =
        "<html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"></head>" +
            "<body style=\"font-family:sans-serif;text-align:center;padding:24px\">" +
            "<h1>Authorization Failed</h1><p>${escape(error)}</p>" +
            "<p>Return to Aharou and try again.</p></body></html>"

    private fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}
