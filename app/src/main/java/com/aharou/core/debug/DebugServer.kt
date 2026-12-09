package com.aharou.core.debug

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** 启动成功的调试服务器句柄；[token] 只在本次进程内有效，重启即换。 */
class DebugServerHandle internal constructor(
    val port: Int,
    val token: String,
    internal val serverSocket: ServerSocket,
    internal val workers: ExecutorService,
) {
    private val stopped = AtomicBoolean(false)

    internal val isStopped: Boolean get() = stopped.get()

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        workers.shutdownNow()
    }
}

/**
 * 仅 debug 构建可用的最小 JSON-RPC 调试服务器（`ServerSocket`，一行请求一行响应）。
 *
 * 三条硬约束，改动时不能松：
 * 1. **只有调试构建能启动**：[start] 的 `debugBuild` 为 false 时直接返回 null，一个字节都不监听。
 *    接入方用 `ApplicationInfo.FLAG_DEBUGGABLE` 判定（本项目没开 `buildFeatures.buildConfig`，
 *    没有 `BuildConfig.DEBUG` 可用，FLAG_DEBUGGABLE 与 release 签名构建的语义等价）。
 * 2. **监听 0.0.0.0，但非回环必须带 token**：回环（`adb forward` 通道）免鉴权；局域网来源必须
 *    在请求里带启动时随机生成的 token（`params.token` 或顶层 `token`），比较为常量时间。
 * 3. **失败静默、不阻塞启动**：绑定失败 / 线程起不来只返回 null，绝不抛到调用方。
 *
 * 不做的事：不在 Application 自动启动（由接入方显式调用，见 [DebugServerEntry]）；不做写操作；
 * 不写日志文件、不读任意路径。
 *
 * 接入方式（`adb forward tcp:5321 tcp:5321` 后）：
 * ```
 * echo '{"jsonrpc":"2.0","id":1,"method":"ping"}' | nc 127.0.0.1 5321
 * ```
 * 局域网来源（同一 Wi-Fi 的电脑直连手机 IP）每个请求都要带 token：
 * ```
 * {"jsonrpc":"2.0","id":1,"method":"list_sessions","params":{"token":"<启动时拿到的 token>"}}
 * ```
 */
object DebugServer {

    /** 5321 不在 IANA 常见服务端口里，且不与项目里 OAuth 回调端口段冲突。 */
    const val DEFAULT_PORT = 5321

    private const val MAX_REQUEST_CHARS = 64 * 1024
    private const val SOCKET_TIMEOUT_MS = 30_000
    private const val MAX_CONNECTIONS = 4
    private const val MAX_REQUESTS_PER_CONNECTION = 200
    private const val TOKEN_BYTES = 24

    /**
     * @param debugBuild 调用方按 `ApplicationInfo.FLAG_DEBUGGABLE` 计算；false 时返回 null
     * @param port 监听端口；被占用时返回 null，不重试、不换端口（换端口会让调用方的 adb forward 失效）
     * @return 句柄（含 token 与 stop()）；任何失败都返回 null
     */
    fun start(
        debugBuild: Boolean,
        sessions: DebugSessionSource,
        logs: DebugLogSource,
        port: Int = DEFAULT_PORT,
    ): DebugServerHandle? {
        if (!debugBuild) return null
        if (port !in 1..65535) return null

        val token = randomToken()
        val serverSocket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(LISTEN_ADDRESS, port), MAX_CONNECTIONS)
            }
        } catch (_: Throwable) {
            return null
        }

        val dispatcher = DebugRpcDispatcher(sessions, logs, token, serverSocket.localPort)
        val workers = Executors.newFixedThreadPool(MAX_CONNECTIONS) { runnable ->
            Thread(runnable, "debug-rpc").apply { isDaemon = true }
        }
        val handle = DebugServerHandle(serverSocket.localPort, token, serverSocket, workers)
        val acceptThread = Thread({ acceptLoop(handle, dispatcher) }, "debug-server").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
        try {
            acceptThread.start()
        } catch (_: Throwable) {
            // 线程起不来就整体回滚，保证调用方看到的仍是「没启动」。
            handle.stop()
            return null
        }
        return handle
    }

    private fun acceptLoop(handle: DebugServerHandle, dispatcher: DebugRpcDispatcher) {
        while (!handle.isStopped) {
            val client = try {
                handle.serverSocket.accept()
            } catch (_: Throwable) {
                if (handle.isStopped) return
                // 单次 accept 失败（比如 fd 耗尽）不该让整个调试口消失，短暂让出后继续。
                runCatching { Thread.sleep(200) }
                continue
            }
            try {
                handle.workers.execute { serve(client, dispatcher) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket, dispatcher: DebugRpcDispatcher) {
        runCatching {
            client.use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = PrintWriter(
                    BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)),
                    true,
                )
                val loopback = socket.inetAddress?.isLoopbackAddress == true
                var served = 0
                while (served < MAX_REQUESTS_PER_CONNECTION) {
                    val line = reader.readLine() ?: break
                    if (line.length > MAX_REQUEST_CHARS) {
                        writer.println(oversizeResponse())
                        break
                    }
                    writer.println(dispatcher.handle(line, loopback))
                    served++
                }
            }
        }
    }

    private fun oversizeResponse(): String =
        """{"jsonrpc":"2.0","id":null,"error":{"code":-32600,"message":"请求过长"}}"""

    private fun randomToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 监听全部网卡：0.0.0.0（回环仍然是其中一种来源，由 socket.inetAddress 判定）。 */
    private const val LISTEN_ADDRESS = "0.0.0.0"
}
