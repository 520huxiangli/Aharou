package com.aharou.feature.agent.domain.mcp

import com.aharou.core.util.FileLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource

/**
 * MCP 旧式「HTTP + SSE」传输（2024-11-05 规范）。
 *
 * 与 [StreamableHttpTransport] 的差别是通信方向和生命周期都反过来了：先 GET 一条长连接，
 * 服务端用 `event: endpoint` 下发投递地址，之后所有 JSON-RPC 请求 POST 到那个地址，
 * 响应与通知都从这条长连接推回来。部分厂商（如百度网盘）的远程 MCP 仍是这个形态，
 * 不实现它就只能把这类服务排除在连接器目录之外。
 *
 * 连接断开后按退避自动重连；有请求在等时先让它们失败，避免界面一直转到超时。
 */
class SseTransport(
    private val endpoint: String,
    private val client: OkHttpClient,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val json: Json = DEFAULT_JSON
) : McpTransport {

    private companion object {
        const val TAG = "McpSseTransport"
        val JSON_MEDIA = "application/json".toMediaType()

        /** 单条请求的等待上限：远程工具调用可能很慢，比真实网络超时留足余量。 */
        const val REQUEST_TIMEOUT_MS = 60_000L

        /** 等 endpoint 事件的上限：连接建立后服务端应立刻下发。 */
        const val ENDPOINT_WAIT_TRIES = 50
        const val ENDPOINT_WAIT_MS = 200L

        /** 重连退避上限，防止服务端持续拒绝时刷屏。 */
        const val MAX_RECONNECT_DELAY_MS = 5_000L

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val idCounter = AtomicLong(0)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()

    @Volatile
    private var messageEndpoint: String? = null

    @Volatile
    private var closed = false

    @Volatile
    private var sseCall: Call? = null

    @Volatile
    private var notificationHandler: ((String, JsonElement?) -> Unit)? = null

    init {
        startSseLoop()
    }

    override fun setNotificationHandler(handler: ((method: String, params: JsonElement?) -> Unit)?) {
        notificationHandler = handler
    }

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse =
        withContext(Dispatchers.IO) {
            val id = idCounter.incrementAndGet()
            val body = json.encodeToString(JsonRpcRequest.serializer(), JsonRpcRequest(id, method, params))
            val deferred = CompletableDeferred<JsonRpcResponse>()
            pending[id] = deferred
            try {
                FileLogger.d(TAG, "→ [$method] id=$id")
                post(body)
                withTimeout(REQUEST_TIMEOUT_MS) { deferred.await() }
            } finally {
                pending.remove(id)
            }
        }

    override suspend fun notify(method: String, params: JsonObject?) {
        withContext(Dispatchers.IO) {
            val body = json.encodeToString(JsonRpcNotification.serializer(), JsonRpcNotification(method, params))
            post(body)
        }
    }

    /** 把一条 JSON-RPC 报文投递到服务端下发的 endpoint；响应体本身不用读（202 或空）。 */
    private suspend fun post(body: String) {
        val target = awaitEndpoint()
        val request = Request.Builder()
            .url(target)
            .post(body.toRequestBody(JSON_MEDIA))
            .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw McpException(message = "SSE 消息投递失败：HTTP ${response.code}")
            }
        }
    }

    private suspend fun awaitEndpoint(): String {
        messageEndpoint?.let { return it }
        repeat(ENDPOINT_WAIT_TRIES) {
            delay(ENDPOINT_WAIT_MS)
            messageEndpoint?.let { return it }
        }
        throw McpException(message = "SSE 服务端未下发 message 端点，请检查地址是否以 /sse 结尾")
    }

    private fun startSseLoop() {
        scope.launch {
            var failures = 0
            while (!closed) {
                try {
                    // 重连后服务端可能下发新的 endpoint，旧地址未必还能投递。
                    messageEndpoint = null
                    val request = Request.Builder()
                        .url(endpoint)
                        .header("Accept", "text/event-stream")
                        .apply { extraHeaders.forEach { (k, v) -> header(k, v) } }
                        .build()
                    // SSE 是长连接：关掉读超时，否则空闲一段时间就会被 OkHttp 自己掐断。
                    val sseClient = client.newBuilder()
                        .readTimeout(0, TimeUnit.MILLISECONDS)
                        .build()
                    val call = sseClient.newCall(request)
                    sseCall = call
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            throw McpException(message = "SSE 连接失败：HTTP ${response.code}")
                        }
                        val source = response.body?.source()
                            ?: throw McpException(message = "SSE 响应没有正文")
                        failures = 0
                        readEvents(source)
                    }
                    if (!closed) throw McpException(message = "SSE 连接已断开")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (closed) return@launch
                    // 长连接断了，还挂着的请求不会再有回包：先失败掉，别让界面白等。
                    failPending(e)
                    failures++
                    delay((1_000L * failures).coerceAtMost(MAX_RECONNECT_DELAY_MS))
                }
            }
        }
    }

    private fun readEvents(source: BufferedSource) {
        var event = "message"
        val data = StringBuilder()
        while (!closed) {
            val line = source.readUtf8Line() ?: break
            when {
                line.isEmpty() -> {
                    if (data.isNotEmpty()) handleEvent(event, data.toString())
                    event = "message"
                    data.clear()
                }
                line.startsWith("event:") -> event = line.substringAfter(":").trim()
                line.startsWith("data:") -> {
                    val chunk = line.substringAfter(":").removePrefix(" ")
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(chunk)
                }
                // 以冒号开头的是注释（keep-alive），忽略。
                    line.startsWith(":") -> Unit
            }
        }
    }

    private fun handleEvent(event: String, data: String) {
        if (event == "endpoint") {
            messageEndpoint = resolveEndpoint(data.trim())
            return
        }
        runCatching {
            val obj = json.parseToJsonElement(data) as? JsonObject ?: return
            val id = obj["id"]?.jsonPrimitive?.longOrNull
            if (id != null) {
                pending.remove(id)?.complete(json.decodeFromJsonElement(JsonRpcResponse.serializer(), obj))
            } else {
                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                if (method != null) notificationHandler?.invoke(method, obj["params"])
            }
        }
    }

    private fun resolveEndpoint(raw: String): String {
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val base = java.net.URI(endpoint)
        val origin = "${base.scheme}://${base.authority}"
        return origin + if (raw.startsWith("/")) raw else "/$raw"
    }

    private fun failPending(cause: Throwable) {
        if (pending.isEmpty()) return
        val e = McpException(message = "SSE 连接中断：${cause.message ?: cause::class.java.simpleName}", cause = cause)
        pending.values.toList().forEach { it.completeExceptionally(e) }
        pending.clear()
    }

    override fun close() {
        if (closed) return
        closed = true
        sseCall?.cancel()
        failPending(McpException(message = "传输已关闭"))
        scope.cancel()
    }
}
