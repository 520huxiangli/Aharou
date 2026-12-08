package com.aharou.feature.plugin.runtime

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.aharou.core.util.FileLogger
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** 二进制单次请求的响应或入站请求回复。 */
data class BinaryResult(
    val meta: JsonObject = JsonObject(emptyMap()),
    val payload: ByteArray = BinaryFrame.EMPTY_BYTES
) {
    override fun equals(other: Any?): Boolean =
        other is BinaryResult && meta == other.meta && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * meta.hashCode() + payload.contentHashCode()
}

/**
 * 流的一个块。[terminal] 标记成功终态：即使没有 payload，终态元数据也要交付，
 * 否则插件只能在最后一个数据块里塞状态，取消与失败就分不出来。
 */
data class BinaryStreamChunk(
    val meta: JsonObject = JsonObject(emptyMap()),
    val payload: ByteArray = BinaryFrame.EMPTY_BYTES,
    val terminal: Boolean = false
) {
    override fun equals(other: Any?): Boolean = other is BinaryStreamChunk &&
        meta == other.meta && payload.contentEquals(other.payload) && terminal == other.terminal

    override fun hashCode(): Int = 31 * (31 * meta.hashCode() + payload.contentHashCode()) + terminal.hashCode()
}

/** 插件主动发来的二进制请求。 */
data class BinaryIncomingRequest(
    val method: String,
    val meta: JsonObject,
    val payload: ByteArray = BinaryFrame.EMPTY_BYTES
) {
    override fun equals(other: Any?): Boolean = other is BinaryIncomingRequest &&
        method == other.method && meta == other.meta && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * (31 * method.hashCode() + meta.hashCode()) + payload.contentHashCode()
}

interface BinarySocketConnection : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
}

/**
 * 拿到一条已连接的双向字节流。抽成接口是为了让测试能塞内存管道，
 * 不必真起 Unix socket；生产路径见 [LocalSocketBinaryConnector]。
 */
fun interface BinaryConnector {
    suspend fun connect(): BinarySocketConnection
}

/** 走文件系统命名空间的 Unix Domain Socket 连接器（宿主编译插件时预先建好 socket 文件）。 */
class LocalSocketBinaryConnector(private val hostSockFile: File) : BinaryConnector {
    override suspend fun connect(): BinarySocketConnection = withContext(Dispatchers.IO) {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(hostSockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            object : BinarySocketConnection {
                override val inputStream: InputStream = socket.inputStream
                override val outputStream: OutputStream = socket.outputStream
                override fun close() {
                    runCatching { socket.shutdownInput() }
                    runCatching { socket.shutdownOutput() }
                    socket.close()
                }
            }
        } catch (e: Throwable) {
            runCatching { socket.close() }
            throw e
        }
    }
}

/**
 * 宿主与插件进程之间的二进制多路复用通道。
 *
 * 一条连接上同时跑：宿主发起的请求、插件发起的请求（host API）、单向事件与流式响应。
 * 协议层见 [PluginBinaryCodec]。
 *
 * 几处关键约定：
 * - streamId 由宿主从 1 起每次 +2（奇数），插件发起的请求必须落在 `>= 0x80000001` 的高位段，
 *   两侧因此天然不会撞号；
 * - 连接后先做 PING/PONG 握手，`token` 由宿主下发、`window` 用于协商流控，插件不回 `window`
 *   视为不支持流控，流式上传与窗口更新都会被拒；
 * - 写队列分控制帧与数据帧两条：控制帧（RESP/ERR/WINDOW_UPDATE）永远优先，
 *   否则大流量上传会把取消和窗口更新堵在最后。
 */
class PluginBinaryChannel(
    private val pluginId: String,
    private val connector: BinaryConnector,
    private val ipcToken: String,
    private val onRequest: suspend (BinaryIncomingRequest) -> BinaryResult,
    private val onEvent: (method: String, meta: JsonObject, payload: ByteArray) -> Unit,
    private val onClosed: () -> Unit = {},
    private val chunkSize: Int = PluginBinaryCodec.DEFAULT_CHUNK_BYTES,
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS
) : Closeable {
    constructor(
        pluginId: String,
        hostSockFile: File,
        ipcToken: String,
        onRequest: suspend (BinaryIncomingRequest) -> BinaryResult,
        onEvent: (method: String, meta: JsonObject, payload: ByteArray) -> Unit,
        onClosed: () -> Unit = {},
        chunkSize: Int = PluginBinaryCodec.DEFAULT_CHUNK_BYTES,
        handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS
    ) : this(pluginId, LocalSocketBinaryConnector(hostSockFile), ipcToken, onRequest, onEvent,
        onClosed, chunkSize, handshakeTimeoutMs)

    private data class Packet(val frame: BinaryFrame, val ack: CompletableDeferred<Unit>? = null)
    private data class StreamItem(val chunk: BinaryStreamChunk, val cost: Int = 0)

    /**
     * 一次在途调用。[upload] 表示本端持续发数据（发完才允许对端给终态），
     * [streaming] 表示对端持续发数据（块走 [chunks] 交给调用方消费）。
     */
    private class Call(val streaming: Boolean, val upload: Boolean) {
        val result = CompletableDeferred<BinaryResult>()
        val chunks = if (streaming) Channel<StreamItem>(WINDOW / MIN_COST + 1) else null
        val sendCredit = AtomicInteger(WINDOW)
        val creditChanged = Channel<Unit>(Channel.CONFLATED)
        var receiveCredit = WINDOW
        var receivedHeader = false
        var fragmented = false
        var meta = EMPTY_META
        var accumulator: ByteArrayOutputStream? = null
        var streamBytes: Long = 0
        var reserved = 0
        var done = false
        var submitted = false
        @Volatile var uploadEnding = false
    }

    /** 插件发来、正在接收或正在处理的一条请求；[reserved] 记已占用的缓冲预算。 */
    private class Inbound(val method: String, val meta: JsonObject, var reserved: Int) {
        val sendCredit = AtomicInteger(WINDOW)
        val creditChanged = Channel<Unit>(Channel.CONFLATED)
        var accumulator: ByteArrayOutputStream? = null
        var job: Job? = null
        var expiry: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private val streamIdCounter = AtomicInteger(1)
    private val closed = AtomicBoolean(false)
    private val lifecycle = Any()
    private val calls = ConcurrentHashMap<UInt, Call>()
    private val inbound = ConcurrentHashMap<UInt, Inbound>()
    private val inboundHandlers = AtomicInteger()
    private val queuedBytes = AtomicInteger()
    private val controlQueue = Channel<Packet>(CONTROL_QUEUE_SIZE)
    private val dataQueue = Channel<Packet>(MAX_CALLS * 2)
    private val events = Channel<BinaryFrame>(EVENT_QUEUE_SIZE)
    private val writeChunkBytes = chunkSize.coerceIn(1, PluginBinaryCodec.DEFAULT_CHUNK_BYTES)

    @Volatile private var connection: BinarySocketConnection? = null
    @Volatile private var connected = false

    /** 对端 PONG 回报的窗口与本端一致时才启用流控；不一致按「对端不支持」处理。 */
    @Volatile private var creditNegotiated = false

    val isConnected: Boolean get() = connected && !closed.get()
    val activeRequests: Int get() = calls.size + inbound.size

    /**
     * 建立连接并完成握手。重复调用是幂等的；握手失败会关掉这条连接，
     * 因为半握手状态下的字节流已经不可信，重连必须重新开 socket。
     */
    suspend fun connect() = connectMutex.withLock {
        if (isConnected) return@withLock
        if (closed.get()) throw unavailable()
        val conn = try {
            connector.connect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PluginProcessException("PLUGIN_IPC_CONNECT_FAILED", "[$pluginId] 连接 IPC socket 失败: ${e.message}")
        }
        try {
            synchronized(lifecycle) {
                if (closed.get()) throw unavailable()
                connection = conn
            }
            performHandshake(conn)
            synchronized(lifecycle) {
                if (closed.get()) throw unavailable()
                connected = true
            }
        } catch (e: Throwable) {
            runCatching { conn.close() }
            if (e is CancellationException || e is PluginProcessException) throw e
            throw PluginProcessException("PLUGIN_IPC_HANDSHAKE_FAILED", "[$pluginId] IPC 握手失败: ${e.message}")
        }
        scope.launch { writeLoop(conn.outputStream) }
        scope.launch { readLoop(conn.inputStream) }
        scope.launch {
            for (frame in events) {
                try {
                    val meta = PluginBinaryCodec.decodeMeta(frame.meta)
                    val method = string(meta, "method") ?: string(meta, "name") ?: string(meta, "event") ?: "plugin.event"
                    onEvent(method, meta, frame.payload)
                } catch (e: Exception) {
                    FileLogger.w(TAG, "[$pluginId] 处理二进制事件失败", e)
                } finally {
                    release(frame.meta.size + frame.payload.size)
                }
            }
        }
    }

    /** 单次请求：等一个完整 RESP。 */
    suspend fun request(
        method: String,
        metaParams: JsonObject = EMPTY_META,
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): BinaryResult = exchange(method, payload.size, timeoutMs) { id, call ->
        sendRequest(id, call, method, metaParams, payload)
        call.result.await()
    }

    /**
     * 流式请求：逐块交付，最后一块带 `terminal = true`。
     * 每个块消费后归还窗口额度；不归还的话窗口守恒会被调用方忘记 emit 打破。
     */
    fun openStream(
        method: String,
        metaParams: JsonObject = EMPTY_META,
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): Flow<BinaryStreamChunk> = flow {
        exchange(method, payload.size, timeoutMs, streaming = true) { id, call ->
            sendRequest(id, call, method, metaParams, payload)
            for (item in checkNotNull(call.chunks)) {
                emit(item.chunk)
                val update = synchronized(call) {
                    call.receiveCredit += item.cost
                    item.cost > 0 && !call.done && creditNegotiated
                }
                if (update) enqueueControl(frame(BinaryFrameType.WINDOW_UPDATE, id,
                    buildJsonObject { put("bytes", item.cost) }))
            }
        }
    }

    /**
     * 流式上传：请求头先发，正文按 [payload] 逐块发，发完补 STREAM_END 再等响应。
     *
     * 发送协程与等待响应的语句放在同一 [coroutineScope] 里：响应可能先于正文发完到达
     * （插件拒绝或取消），这时必须立刻停发，不能把剩余字节白灌进 socket。
     */
    suspend fun upload(
        method: String,
        metaParams: JsonObject,
        payload: Flow<ByteArray>,
        timeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ): BinaryResult = exchange(method, 0, timeoutMs, upload = true) { id, call ->
        if (!creditNegotiated) throw PluginProcessException("BINARY_UNSUPPORTED", "[$pluginId] 对端不支持流式上传")
        sendRequest(id, call, method, metaParams, BinaryFrame.EMPTY_BYTES)
        coroutineScope {
            val sender = launch {
                payload.collect { bytes ->
                    sendPayload(id, bytes) { size -> takeCredit(call, PluginBinaryCodec.streamFrameCost(0, size)) }
                }
                call.uploadEnding = true
                send(frame(BinaryFrameType.STREAM_END, id, buildJsonObject { put("ok", true) }))
            }
            try {
                call.result.await()
            } finally {
                sender.cancel()
            }
        }
    }

    /**
     * 申请 streamId、登记 [Call]、装超时、收尾清理。
     *
     * 收尾必须连同 [Call] 一起摘掉并归还缓冲预算，否则一个超时请求就会永久吃掉 48MB 预算里的一份，
     * 连超 MAX_CALLS 次后通道全卡死。`cancelPeer` 只在请求确实发出去过时补发，
     * 免得凭空给一个不存在的对端调用发取消帧。
     */
    private suspend fun <T : Any> exchange(
        method: String,
        payloadBytes: Int,
        timeoutMs: Long,
        streaming: Boolean = false,
        upload: Boolean = false,
        block: suspend (UInt, Call) -> T
    ): T {
        if (!streaming && !upload && payloadBytes > PluginBinaryCodec.MAX_PAYLOAD_BYTES) throw payloadTooLarge()
        val call = Call(streaming, upload)
        val id = synchronized(lifecycle) {
            if (!isConnected) throw unavailable()
            if (calls.size >= MAX_CALLS || !reserve(payloadBytes)) throw limited()
            var next: UInt
            do { next = (streamIdCounter.getAndAdd(2) and Int.MAX_VALUE).toUInt() } while (calls.containsKey(next))
            calls[next] = call
            next
        }
        try {
            return withTimeoutOrNull(timeoutMs) { block(id, call) }
                ?: throw PluginProcessException("PLUGIN_TIMEOUT", "[$pluginId] $method 超时（${timeoutMs}ms）")
        } finally {
            val cancel = synchronized(call) {
                calls.remove(id, call)
                val notify = call.submitted && !call.done
                call.done = true
                call.chunks?.cancel()
                release(call.reserved + payloadBytes)
                notify
            }
            if (cancel) cancelPeer(id)
        }
    }

    /**
     * 先 PING 后读 PONG。读也在 [scope] 里跑并挂超时：裸的 blocking read 一旦对端不吭声就永远卡住，
     * 超时后靠 cancel + 关连接收场。
     */
    private suspend fun performHandshake(conn: BinarySocketConnection) {
        val reply = CompletableDeferred<BinaryFrame?>()
        val io = scope.launch {
            try {
                PluginBinaryCodec.writeFrame(conn.outputStream, frame(BinaryFrameType.PING, 0u,
                    buildJsonObject { put("token", ipcToken); put("window", WINDOW) }))
                reply.complete(PluginBinaryCodec.readFrame(conn.inputStream))
            } catch (e: Exception) {
                reply.completeExceptionally(e)
            }
        }
        try {
            val pong = withTimeoutOrNull(handshakeTimeoutMs) { reply.await() }
            if (pong?.type != BinaryFrameType.PONG || pong.streamId != 0u) {
                throw PluginProcessException("PLUGIN_IPC_HANDSHAKE_FAILED", "[$pluginId] IPC 未收到有效 PONG")
            }
            val meta = PluginBinaryCodec.decodeMeta(pong.meta)
            if (bool(meta, "ok") == false) {
                throw PluginProcessException("PLUGIN_IPC_AUTH_FAILED", "[$pluginId] IPC 鉴权失败")
            }
            creditNegotiated = (meta["window"] as? JsonPrimitive)?.intOrNull == WINDOW
        } finally {
            io.cancel()
        }
    }

    /**
     * 发请求头。payload 超过一个分片时只带 `streamed = true`，正文改走 STREAM_DATA，
     * 保证单帧不会大到把对端读缓冲卡死。
     */
    private suspend fun sendRequest(id: UInt, call: Call, method: String, args: JsonObject, payload: ByteArray) {
        val fragmented = payload.size > writeChunkBytes
        val req = frame(BinaryFrameType.REQ, id, buildJsonObject {
            put("method", method)
            put("args", args)
            put("stream", call.streaming)
            if (fragmented) put("streamed", true)
            if (call.upload) put("upload", true)
        }, if (fragmented) BinaryFrame.EMPTY_BYTES else payload)
        if (!isConnected) throw unavailable()
        send(req) { call.submitted = true }
        if (fragmented) {
            // 对端提前给终态时别再继续投喂剩余字节。
            sendPayload(id, payload) { if (call.result.isCompleted) call.result.await() }
            send(frame(BinaryFrameType.STREAM_END, id))
        }
    }

    private suspend fun sendPayload(id: UInt, bytes: ByteArray, before: suspend (Int) -> Unit) {
        var offset = 0
        while (offset < bytes.size) {
            val size = minOf(writeChunkBytes, bytes.size - offset)
            before(size)
            send(BinaryFrame(BinaryFrameType.STREAM_DATA, id, payload = bytes.copyOfRange(offset, offset + size)))
            offset += size
        }
    }

    /**
     * 占用对端窗口额度。[cost] 大于整个窗口时永远等不到，但调用方保证 cost 已分摊到单帧，
     * 不会超过 [WINDOW]。
     */
    private suspend fun takeCredit(call: Call, cost: Int) {
        while (true) {
            val available = call.sendCredit.get()
            if (available >= cost && call.sendCredit.compareAndSet(available, available - cost)) return
            if (available < cost) call.creditChanged.receive()
        }
    }

    /** 入队并等写循环真正写出（ack）；这保证 `send` 返回后帧已经落到 stream 上。 */
    private suspend fun send(frame: BinaryFrame, queued: () -> Unit = {}) {
        if (frame.meta.size > PluginBinaryCodec.MAX_META_BYTES) {
            throw PluginProcessException("META_TOO_LARGE", "[$pluginId] IPC 帧元数据超出上限")
        }
        val ack = CompletableDeferred<Unit>()
        val queue = if (frame.type == BinaryFrameType.STREAM_DATA) dataQueue else controlQueue
        try {
            queue.send(Packet(frame, ack))
            queued()
            ack.await()
        } catch (e: kotlinx.coroutines.channels.ClosedSendChannelException) {
            throw exited()
        } finally {
            ack.cancel()
        }
    }

    /** 控制帧用 trySend：队列满说明对端长期不读，再等下去只会憋死本端，直接关通道。 */
    private fun enqueueControl(frame: BinaryFrame) {
        if (closed.get()) return
        if (controlQueue.trySend(Packet(frame)).isFailure) {
            FileLogger.w(TAG, "[$pluginId] IPC_LIMIT: 控制帧队列已满")
            close()
        }
    }

    private fun cancelPeer(id: UInt) = enqueueControl(frame(BinaryFrameType.STREAM_END, id,
        buildJsonObject { put("cancelled", true) }))

    /** 单写协程：控制帧优先，其次数据帧；每帧写都有看门狗，写不动就整条通道作废。 */
    private suspend fun writeLoop(output: OutputStream) {
        var packet: Packet? = null
        try {
            while (!closed.get()) {
                val next = controlQueue.tryReceive().getOrNull() ?: dataQueue.tryReceive().getOrNull()
                    ?: select {
                        controlQueue.onReceiveCatching { it.getOrNull() }
                        dataQueue.onReceiveCatching { it.getOrNull() }
                    } ?: break
                packet = next
                // 调用方已超时放弃的帧不必再写，白白占用带宽。
                if (next.ack?.isCancelled == true) continue
                val watchdog = scope.launch {
                    delay(writeTimeoutMs)
                    FileLogger.w(TAG, "[$pluginId] IPC 写入超时")
                    close()
                }
                try {
                    PluginBinaryCodec.writeFrame(output, next.frame)
                    next.ack?.complete(Unit)
                } finally {
                    watchdog.cancel()
                }
                packet = null
            }
        } catch (e: Exception) {
            if (!closed.get()) FileLogger.w(TAG, "[$pluginId] IPC 写入失败: ${e.message}")
        } finally {
            packet?.ack?.completeExceptionally(exited())
            close()
        }
    }

    private fun readLoop(input: InputStream) {
        try {
            while (!closed.get()) dispatch(PluginBinaryCodec.readFrame(input) ?: break)
        } catch (e: Exception) {
            if (!closed.get()) FileLogger.w(TAG, "[$pluginId] IPC 读循环异常: ${e.message}")
        } finally {
            close()
        }
    }

    /**
     * 帧从读线程同步分发。命中不了 [calls] 的 RESP/ERR/STREAM_* 一律当成插件的请求正文，
     * 因为插件发起的请求同样用 STREAM_DATA 续传 payload。
     */
    private fun dispatch(frame: BinaryFrame) {
        when (frame.type) {
            BinaryFrameType.PING -> enqueueControl(BinaryFrame(BinaryFrameType.PONG, frame.streamId, frame.meta))
            BinaryFrameType.PONG -> Unit
            BinaryFrameType.EVENT -> {
                val cost = frame.meta.size + frame.payload.size
                if (!reserve(cost)) throw limited()
                if (events.trySend(frame).isFailure) {
                    release(cost)
                    throw limited()
                }
            }
            BinaryFrameType.REQ -> receiveRequest(frame)
            else -> {
                val call = calls[frame.streamId]
                if (call != null) receiveResult(frame, call) else receiveRequestBody(frame)
            }
        }
    }

    /** 处理发给自己的一次调用的帧；任何协议错都结束该调用并通知对端，不污染其它调用。 */
    private fun receiveResult(frame: BinaryFrame, call: Call) = synchronized(call) {
        if (call.done) return@synchronized
        try {
            val meta = PluginBinaryCodec.decodeMeta(frame.meta)
            when (frame.type) {
                BinaryFrameType.ERR -> finish(call, remoteError(meta))
                BinaryFrameType.WINDOW_UPDATE -> {
                    if (!call.upload || !creditNegotiated || frame.payload.isNotEmpty()) throw protocolError()
                    val bytes = (meta["bytes"] as? JsonPrimitive)?.intOrNull ?: 0
                    if (bytes !in 1..WINDOW || call.sendCredit.addAndGet(bytes) > WINDOW) throw limited()
                    call.creditChanged.trySend(Unit)
                }
                BinaryFrameType.RESP -> {
                    if (call.receivedHeader) throw protocolError()
                    call.receivedHeader = true
                    call.fragmented = bool(meta, "streamed") == true
                    if (call.fragmented) {
                        if (call.streaming) {
                            // 分片流的第一帧本身可能就是数据块，除 `streamed` 外还有别的元数据时照常入流。
                            if (meta.keys.any { it != "streamed" } || frame.payload.isNotEmpty()) queueStream(call, frame, meta)
                        } else {
                            appendResult(call, frame)
                            call.meta = JsonObject(meta.filterKeys { it != "streamed" })
                        }
                    } else {
                        if (!call.streaming) appendResult(call, frame)
                        completeResult(call, frame, meta)
                    }
                }
                BinaryFrameType.STREAM_DATA -> {
                    if (call.streaming) queueStream(call, frame, meta)
                    else {
                        if (!call.fragmented || frame.meta.isNotEmpty()) throw protocolError()
                        appendResult(call, frame)
                    }
                }
                BinaryFrameType.STREAM_END -> {
                    val error = terminalError(meta)
                    if (error != null) finish(call, error)
                    else {
                        if (!call.streaming && !call.fragmented) throw protocolError()
                        if (!call.streaming) appendResult(call, frame)
                        completeResult(call, frame, JsonObject(call.meta + meta))
                    }
                }
                else -> throw protocolError()
            }
        } catch (e: Exception) {
            finish(call, e as? PluginProcessException ?: protocolError())
            cancelPeer(frame.streamId)
        }
    }

    /** 非流式响应的正文累积；每一步都先占预算再落盘，超预算即失败而不是把内存吃满。 */
    private fun appendResult(call: Call, frame: BinaryFrame) {
        val current = call.accumulator?.size() ?: 0
        if (current.toLong() + frame.payload.size > PluginBinaryCodec.MAX_STREAM_BYTES) throw payloadTooLarge()
        val bytes = frame.meta.size + frame.payload.size
        if (!reserve(bytes)) throw limited()
        call.reserved += bytes
        if (frame.payload.isNotEmpty()) {
            val out = call.accumulator ?: ByteArrayOutputStream().also { call.accumulator = it }
            out.write(frame.payload)
        }
    }

    /** 流式块入流并先扣接收窗口；扣不动就是调用方消费太慢，按超限失败，不无限缓冲。 */
    private fun queueStream(call: Call, frame: BinaryFrame, meta: JsonObject) {
        if (call.streamBytes + frame.payload.size > PluginBinaryCodec.MAX_STREAM_BYTES) throw payloadTooLarge()
        call.streamBytes += frame.payload.size
        val cost = PluginBinaryCodec.streamFrameCost(frame.meta.size, frame.payload.size)
        if (cost > call.receiveCredit) throw limited()
        call.receiveCredit -= cost
        if (checkNotNull(call.chunks).trySend(StreamItem(BinaryStreamChunk(meta, frame.payload), cost)).isFailure) {
            throw limited()
        }
    }

    /**
     * 终态收尾。上传调用必须等本端 STREAM_END 发出去（[Call.uploadEnding]）才允许对端给终态，
     * 否则响应与正文交错时会出现「响应已到、正文还在发」的错判。
     */
    private fun completeResult(call: Call, frame: BinaryFrame, meta: JsonObject) {
        if (call.upload && !call.uploadEnding) throw protocolError()
        val error = if (call.streaming) terminalError(meta) else null
        if (error != null) {
            finish(call, error)
            return
        }
        if (call.streaming) {
            if (call.streamBytes + frame.payload.size > PluginBinaryCodec.MAX_STREAM_BYTES) throw payloadTooLarge()
            if (frame.meta.size + frame.payload.size > WINDOW) throw limited()
            if (meta.isNotEmpty() || frame.payload.isNotEmpty()) {
                if (checkNotNull(call.chunks).trySend(StreamItem(BinaryStreamChunk(meta, frame.payload, terminal = true))).isFailure) {
                    throw limited()
                }
            }
            finish(call)
        } else {
            val bytes = call.accumulator?.toByteArray() ?: BinaryFrame.EMPTY_BYTES
            call.accumulator = null
            call.done = true
            call.result.complete(BinaryResult(meta, bytes))
        }
    }

    private fun finish(call: Call, error: PluginProcessException? = null) {
        call.done = true
        call.chunks?.close(error)
        if (error != null) call.result.completeExceptionally(error)
    }

    /**
     * 接收插件发起的请求。id 必须落在高位段，否则视为协议错；
     * 同时限制在途条数与缓冲预算，避免一个插件把宿主拖垮。
     */
    private fun receiveRequest(frame: BinaryFrame) {
        val id = frame.streamId
        if (id < 0x80000001u || inbound.containsKey(id)) {
            sendError(id, protocolError())
            return
        }
        val meta = PluginBinaryCodec.decodeMeta(frame.meta)
        val method = string(meta, "method")
        if (method.isNullOrBlank() || bool(meta, "upload") == true) {
            sendError(id, PluginProcessException(if (method.isNullOrBlank()) "METHOD_MISSING" else "BINARY_UNSUPPORTED",
                "[$pluginId] 不支持该 IPC 请求"))
            return
        }
        val bytes = frame.meta.size + frame.payload.size
        if (inbound.size >= MAX_CALLS || inboundHandlers.get() >= MAX_CALLS || !reserve(bytes)) {
            sendError(id, limited())
            return
        }
        val req = Inbound(method, meta, bytes)
        synchronized(req) {
            synchronized(lifecycle) {
                if (closed.get()) {
                    release(bytes)
                    return
                }
                inbound[id] = req
            }
            if (bool(meta, "streamed") == true) {
                req.accumulator = ByteArrayOutputStream().apply { write(frame.payload) }
                // 分片请求体迟迟收不全时要主动放弃，否则这条 id 会被永久占住。
                req.expiry = scope.launch {
                    delay(DEFAULT_REQUEST_TIMEOUT_MS)
                    synchronized(req) {
                        if (req.job == null && removeInbound(id, req)) {
                            sendError(id, PluginProcessException("IPC_TIMEOUT", "[$pluginId] IPC 请求体接收超时"))
                        }
                    }
                }
            } else dispatchRequest(id, req, meta, frame.payload)
        }
    }

    /** 续收插件请求的正文块或窗口更新；出错时只结束这一条请求并回 ERR。 */
    private fun receiveRequestBody(frame: BinaryFrame) {
        val id = frame.streamId
        val req = inbound[id] ?: return
        synchronized(req) {
            if (inbound[id] !== req) return
            if (frame.type == BinaryFrameType.WINDOW_UPDATE) {
                val meta = PluginBinaryCodec.decodeMeta(frame.meta)
                if (!creditNegotiated || frame.payload.isNotEmpty()) throw limited()
                val bytes = (meta["bytes"] as? JsonPrimitive)?.intOrNull ?: 0
                if (bytes !in 1..WINDOW || req.sendCredit.addAndGet(bytes) > WINDOW) throw limited()
                req.creditChanged.trySend(Unit)
                return
            }
            try {
                val meta = PluginBinaryCodec.decodeMeta(frame.meta)
                if ((frame.type == BinaryFrameType.STREAM_END && isCancelled(meta)) || frame.type == BinaryFrameType.ERR) {
                    req.job?.cancel()
                    if (req.job == null) removeInbound(id, req)
                    return
                }
                val out = req.accumulator ?: throw protocolError()
                if (frame.type != BinaryFrameType.STREAM_DATA && frame.type != BinaryFrameType.STREAM_END) throw protocolError()
                if (frame.type == BinaryFrameType.STREAM_END) terminalError(meta)?.let { throw it }
                if (frame.type == BinaryFrameType.STREAM_DATA && frame.meta.isNotEmpty()) throw protocolError()
                if (out.size().toLong() + frame.payload.size > PluginBinaryCodec.MAX_STREAM_BYTES) throw payloadTooLarge()
                val bytes = frame.meta.size + frame.payload.size
                if (!reserve(bytes)) throw limited()
                req.reserved += bytes
                out.write(frame.payload)
                if (frame.type == BinaryFrameType.STREAM_END) {
                    req.accumulator = null
                    dispatchRequest(id, req, JsonObject(req.meta + meta), out.toByteArray())
                }
            } catch (e: Exception) {
                req.job?.cancel()
                if (req.job == null) removeInbound(id, req)
                sendError(id, e as? PluginProcessException ?: protocolError())
            }
        }
    }

    /**
     * 把请求交给宿主 handler。job 用 LAZY 再 start：先挂完成回调再启动，
     * 否则 handler 瞬间返回时 completion 回调可能先于 `req.job` 赋值跑，导致 Inbound 泄漏。
     */
    private fun dispatchRequest(id: UInt, req: Inbound, meta: JsonObject, payload: ByteArray) {
        req.expiry?.cancel()
        inboundHandlers.incrementAndGet()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val sent = withTimeoutOrNull(DEFAULT_REQUEST_TIMEOUT_MS) {
                    val result = onRequest(BinaryIncomingRequest(req.method, meta, payload))
                    currentCoroutineContext().ensureActive()
                    if (result.payload.size.toLong() > PluginBinaryCodec.MAX_STREAM_BYTES) throw payloadTooLarge()
                    if (!reserve(result.payload.size)) throw limited()
                    try {
                        if (result.payload.size <= writeChunkBytes) {
                            send(frame(BinaryFrameType.RESP, id, result.meta, result.payload))
                        } else {
                            send(frame(BinaryFrameType.RESP, id, JsonObject(result.meta + ("streamed" to JsonPrimitive(true)))))
                            sendPayload(id, result.payload) { size -> takeCredit(req, PluginBinaryCodec.streamFrameCost(0, size)) }
                            send(frame(BinaryFrameType.STREAM_END, id))
                        }
                    } finally {
                        release(result.payload.size)
                    }
                    true
                }
                if (sent == null) sendError(id, PluginProcessException("IPC_TIMEOUT", "[$pluginId] IPC 入站请求超时"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError(id, e as? PluginProcessException ?: PluginProcessException("HOST_ERROR", e.message.orEmpty()))
            }
        }
        req.job = job
        job.invokeOnCompletion {
            synchronized(req) { removeInbound(id, req) }
            inboundHandlers.decrementAndGet()
        }
        job.start()
    }

    private suspend fun takeCredit(req: Inbound, cost: Int) {
        while (true) {
            val available = req.sendCredit.get()
            if (available >= cost && req.sendCredit.compareAndSet(available, available - cost)) return
            if (available < cost) req.creditChanged.receive()
        }
    }

    private fun removeInbound(id: UInt, req: Inbound): Boolean {
        if (!inbound.remove(id, req)) return false
        req.expiry?.cancel()
        release(req.reserved)
        return true
    }

    /** 全局缓冲预算的 CAS 占用；返回 false 表示预算耗尽，调用方按 IPC_LIMIT 失败处理。 */
    private fun reserve(bytes: Int): Boolean {
        while (true) {
            val current = queuedBytes.get()
            if (bytes > BUFFER_BUDGET - current) return false
            if (queuedBytes.compareAndSet(current, current + bytes)) return true
        }
    }

    private fun release(bytes: Int) { queuedBytes.addAndGet(-bytes) }

    private fun sendError(id: UInt, error: PluginProcessException) = enqueueControl(frame(BinaryFrameType.ERR, id,
        buildJsonObject { put("code", error.code.take(128)); put("message", error.message.take(2000)) }))

    /**
     * 解析对端错误。code / message 都截断后再进日志与异常，插件给的超长字符串不进宿主日志体系。
     * 本端专有的错误码被对端原样回传时改写成 [PluginProcessException]-侧的中立码，避免伪造本端状态。
     */
    private fun remoteError(meta: JsonObject, defaultCode: String = "PLUGIN_ERROR"): PluginProcessException {
        val code = string(meta, "code") ?: defaultCode
        val safeCode = if (code in LOCAL_CODES) "PLUGIN_REMOTE_ERROR" else code
        val message = string(meta, "message") ?: "插件返回错误"
        return PluginProcessException(safeCode, "[$pluginId] $message")
    }

    /** 终态元数据里的取消/失败判定；兼容 `result` 嵌套与平铺两种写法。 */
    private fun terminalError(meta: JsonObject): PluginProcessException? {
        val result = meta["result"] as? JsonObject
        val status = string(result ?: EMPTY_META, "status") ?: string(meta, "status")
        val type = string(result ?: EMPTY_META, "type")
        if (isCancelled(meta) || (result != null && isCancelled(result)) || status in CANCELLED_STATUSES || type in CANCELLED_STATUSES) {
            return PluginProcessException("IPC_CANCELLED", "[$pluginId] IPC 流已取消")
        }
        val error = meta["error"] ?: result?.get("error")
        if (error is JsonObject) return remoteError(error)
        if (error != null && error.toString() != "null" || bool(meta, "ok") == false ||
            result?.let { bool(it, "ok") } == false || status in FAILED_STATUSES || type in FAILED_STATUSES) {
            return remoteError(result ?: meta, "IPC_STREAM_FAILED")
        }
        return null
    }

    /*
     * 未连接用 PLUGIN_IPC_UNAVAILABLE 错误码表达：上游是 PluginIpcUnavailableException（继承自 open 的
     * PluginProcessException），Aharou 的 PluginProcessException 目前是 final 且本轮不改传输层，
     * 故这里退回同码的 PluginProcessException——调用方（如 ExternalSessionWatchProtocol）只按 code 判断。
     */
    private fun unavailable() = PluginProcessException("PLUGIN_IPC_UNAVAILABLE", "[$pluginId] 二进制 IPC 通道未连接")
    private fun exited() = PluginProcessException("PLUGIN_EXITED", "[$pluginId] 二进制 IPC 通道已关闭")
    private fun limited() = PluginProcessException("IPC_LIMIT", "[$pluginId] IPC 请求数或缓冲字节超出上限")
    private fun payloadTooLarge() = PluginProcessException("PAYLOAD_TOO_LARGE", "[$pluginId] 有限 RPC payload 超出上限")
    private fun protocolError() = PluginProcessException("PLUGIN_PROTOCOL_ERROR", "[$pluginId] IPC 帧不符合请求状态")

    /** 关闭是幂等的；先把在途调用与排队帧全部以「通道已关闭」失败掉，再关 socket 与协程作用域。 */
    override fun close() {
        synchronized(lifecycle) {
            if (!closed.compareAndSet(false, true)) return
            connected = false
        }
        val ex = exited()
        controlQueue.close()
        dataQueue.close()
        events.close()
        while (true) controlQueue.tryReceive().getOrNull()?.let { it.ack?.completeExceptionally(ex) } ?: break
        while (true) dataQueue.tryReceive().getOrNull()?.let { it.ack?.completeExceptionally(ex) } ?: break
        while (true) events.tryReceive().getOrNull()?.let { release(it.meta.size + it.payload.size) } ?: break
        calls.values.forEach { call -> synchronized(call) { if (!call.done) finish(call, ex) } }
        inbound.forEach { (id, req) ->
            synchronized(req) {
                req.job?.cancel()
                if (req.job == null) removeInbound(id, req)
            }
        }
        runCatching { connection?.close() }
        connection = null
        scope.cancel()
        runCatching { onClosed() }
    }

    private companion object {
        const val TAG = "PluginBinaryChannel"
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 120_000L
        const val DEFAULT_WRITE_TIMEOUT_MS = 10_000L

        /** 同时在途的调用上限，与 [dataQueue] 容量绑定；超限快速失败而不是无限排队。 */
        const val MAX_CALLS = 8
        const val WINDOW = PluginBinaryCodec.STREAM_WINDOW_BYTES
        const val MIN_COST = PluginBinaryCodec.MIN_STREAM_FRAME_COST

        /** 整条通道的缓冲预算：请求体、事件与在途正文共用，防止插件把宿主内存吃穿。 */
        const val BUFFER_BUDGET = 48 * 1024 * 1024
        const val CONTROL_QUEUE_SIZE = 32
        const val EVENT_QUEUE_SIZE = 8
        val EMPTY_META = JsonObject(emptyMap())
        val CANCELLED_STATUSES = setOf("cancelled", "canceled", "aborted")
        val FAILED_STATUSES = setOf("failed", "error")

        /** 本端独有的错误码；对端原样回传时会被降级成 PLUGIN_REMOTE_ERROR。 */
        val LOCAL_CODES = setOf("PLUGIN_IPC_UNAVAILABLE", "PLUGIN_IPC_NOT_CONNECTED", "PLUGIN_IPC_CLOSED", "PLUGIN_EXITED", "PLUGIN_TIMEOUT")

        fun bool(meta: JsonObject, key: String) = (meta[key] as? JsonPrimitive)?.booleanOrNull
        fun string(meta: JsonObject, key: String) = (meta[key] as? JsonPrimitive)?.contentOrNull
        fun isCancelled(meta: JsonObject) = bool(meta, "cancelled") == true || bool(meta, "cancel") == true
        fun frame(type: BinaryFrameType, id: UInt, meta: JsonObject = EMPTY_META, payload: ByteArray = BinaryFrame.EMPTY_BYTES) =
            BinaryFrame(type, id, PluginBinaryCodec.encodeMeta(meta), payload)
    }
}
