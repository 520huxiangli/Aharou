package com.aharou.feature.plugin.runtime

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 二进制多路复用帧类型。
 *
 * 宿主发起的请求用奇数 streamId，插件发起的请求用高位段，两者共用一条 socket 也不会撞号。
 */
enum class BinaryFrameType(val code: Byte) {
    REQ(1),
    RESP(2),
    ERR(3),
    STREAM_DATA(4),
    STREAM_END(5),
    EVENT(6),
    PING(7),
    PONG(8),
    WINDOW_UPDATE(9);

    companion object {
        private val byCode = entries.associateBy { it.code }

        fun fromCode(code: Byte): BinaryFrameType =
            byCode[code] ?: throw IOException("不支持的二进制帧类型: $code")
    }
}

/**
 * 单帧二进制协议数据单元。
 *
 * [meta] 是 UTF-8 JSON 对象字节（方法名、状态码这类小字段），[payload] 是原始字节：
 * 大块正文只走 payload，不重复编码进 JSON，否则一张图片就会把 meta 撑爆。
 * data class 对 ByteArray 只比引用，故手写 equals/hashCode 做内容比较。
 */
data class BinaryFrame(
    val type: BinaryFrameType,
    val streamId: UInt,
    val meta: ByteArray = EMPTY_BYTES,
    val payload: ByteArray = EMPTY_BYTES
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BinaryFrame) return false
        return type == other.type &&
            streamId == other.streamId &&
            meta.contentEquals(other.meta) &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + streamId.hashCode()
        result = 31 * result + meta.contentHashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        val EMPTY_BYTES = ByteArray(0)
    }
}

/**
 * 宿主与插件进程间 Unix Domain Socket 的二进制帧编解码器。
 *
 * 16 字节大端帧头格式：
 * - magic: Short = 0x4143 ('A','C')
 * - version: Byte = 1
 * - type: Byte (1..9)
 * - streamId: UInt (4B)
 * - metaLen: UInt (4B)
 * - payloadLen: UInt (4B)
 * 后接 `meta`（UTF-8 JSON 对象字节）与 `payload`（原始字节）。
 *
 * 长度先判上限再分配数组：帧头由对端给出，不设上限时一个坏帧就能申请到 OOM。
 * 版本号只认 1，不做向前兼容——两端随 App 一起发版，混版本直接报错好过静默错解析。
 */
object PluginBinaryCodec {
    const val MAGIC: Short = 0x4143
    const val VERSION: Byte = 1
    const val HEADER_BYTES: Int = 16
    const val MAX_META_BYTES: Int = 1 * 1024 * 1024
    const val MAX_PAYLOAD_BYTES: Int = 16 * 1024 * 1024
    const val MAX_STREAM_BYTES: Long = 64L * 1024 * 1024
    const val DEFAULT_CHUNK_BYTES: Int = 64 * 1024
    const val STREAM_WINDOW_BYTES: Int = 256 * 1024
    const val MIN_STREAM_FRAME_COST: Int = 4 * 1024

    /**
     * 流控记账用的帧成本，按不低于 [MIN_STREAM_FRAME_COST] 计。
     * 小帧实际占用远小于 4KB，若按真实字节扣窗口，几十万次小帧的往返开销会压过数据本身。
     */
    fun streamFrameCost(metaBytes: Int, payloadBytes: Int): Int =
        maxOf(MIN_STREAM_FRAME_COST, HEADER_BYTES + metaBytes + payloadBytes)

    private const val SMALL_FRAME_COALESCE_BYTES = 4 * 1024
    private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /**
     * 从 [input] 读取完整的一帧。流在帧边界正常结束时返回 `null`；
     * 半截 EOF、非法 magic、不支持的 version/type 或长度超限均抛出 [IOException]。
     *
     * 「帧边界 EOF 返回 null」与「半截 EOF 抛错」必须区分开：前者是插件正常退出，
     * 后者是协议损坏，混成一个会让对端悄悄吞掉半个请求。
     */
    fun readFrame(input: InputStream): BinaryFrame? {
        val header = ByteArray(HEADER_BYTES)
        var offset = 0
        while (offset < HEADER_BYTES) {
            val read = input.read(header, offset, HEADER_BYTES - offset)
            if (read == -1) {
                if (offset == 0) return null
                throw EOFException("读取二进制帧头时流提前结束（已读 $offset/$HEADER_BYTES 字节）")
            }
            if (read == 0) continue
            offset += read
        }

        val buf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val magic = buf.short
        if (magic != MAGIC) {
            throw IOException("非法的二进制帧魔数: 0x%04x".format(magic.toInt() and 0xFFFF))
        }
        val version = buf.get()
        if (version != VERSION) {
            throw IOException("不支持的二进制协议版本: $version")
        }
        val type = BinaryFrameType.fromCode(buf.get())
        val streamId = buf.int.toUInt()
        val metaLen = buf.int.toUInt()
        val payloadLen = buf.int.toUInt()

        if (metaLen.toLong() > MAX_META_BYTES) {
            throw IOException("meta 长度超过上限: $metaLen > $MAX_META_BYTES")
        }
        if (payloadLen.toLong() > MAX_PAYLOAD_BYTES) {
            throw IOException("payload 长度超过上限: $payloadLen > $MAX_PAYLOAD_BYTES")
        }

        val meta = if (metaLen == 0u) {
            BinaryFrame.EMPTY_BYTES
        } else {
            ByteArray(metaLen.toInt()).also { readFully(input, it) }
        }
        val payload = if (payloadLen == 0u) {
            BinaryFrame.EMPTY_BYTES
        } else {
            ByteArray(payloadLen.toInt()).also { readFully(input, it) }
        }
        return BinaryFrame(type = type, streamId = streamId, meta = meta, payload = payload)
    }

    /**
     * 将 [frame] 编码并写入 [output]，写入后刷新输出流。
     *
     * 小帧拼成一次 write：socket 上每个 write 都是一次 syscall，
     * 流式响应里成千上万个小帧分两次写会让延迟翻倍。
     */
    fun writeFrame(output: OutputStream, frame: BinaryFrame) {
        if (frame.meta.size > MAX_META_BYTES) {
            throw IOException("meta 长度超过上限: ${frame.meta.size} > $MAX_META_BYTES")
        }
        if (frame.payload.size > MAX_PAYLOAD_BYTES) {
            throw IOException("payload 长度超过上限: ${frame.payload.size} > $MAX_PAYLOAD_BYTES")
        }

        val bodyBytes = frame.meta.size + frame.payload.size
        if (bodyBytes <= SMALL_FRAME_COALESCE_BYTES) {
            val combined = ByteArray(HEADER_BYTES + bodyBytes)
            val buf = ByteBuffer.wrap(combined).order(ByteOrder.BIG_ENDIAN)
            writeHeader(buf, frame)
            if (frame.meta.isNotEmpty()) {
                System.arraycopy(frame.meta, 0, combined, HEADER_BYTES, frame.meta.size)
            }
            if (frame.payload.isNotEmpty()) {
                System.arraycopy(frame.payload, 0, combined, HEADER_BYTES + frame.meta.size, frame.payload.size)
            }
            output.write(combined)
        } else {
            val header = ByteArray(HEADER_BYTES)
            writeHeader(ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN), frame)
            output.write(header)
            if (frame.meta.isNotEmpty()) output.write(frame.meta)
            if (frame.payload.isNotEmpty()) output.write(frame.payload)
        }
        output.flush()
    }

    fun encodeMeta(meta: JsonObject): ByteArray =
        if (meta.isEmpty()) BinaryFrame.EMPTY_BYTES else meta.toString().toByteArray(Charsets.UTF_8)

    /** meta 必须是 JSON 对象；坏 JSON 一律转成 [IOException]，调用方只按通道错误处理。 */
    fun decodeMeta(bytes: ByteArray): JsonObject {
        if (bytes.isEmpty()) return JsonObject(emptyMap())
        val text = bytes.toString(Charsets.UTF_8)
        val parsed = try {
            JSON.parseToJsonElement(text)
        } catch (e: Exception) {
            throw IOException("二进制帧 meta 不是合法 JSON: ${e.message}", e)
        }
        return parsed as? JsonObject
            ?: throw IOException("二进制帧 meta 必须是 JSON 对象")
    }

    private fun writeHeader(buf: ByteBuffer, frame: BinaryFrame) {
        buf.putShort(MAGIC)
        buf.put(VERSION)
        buf.put(frame.type.code)
        buf.putInt(frame.streamId.toInt())
        buf.putInt(frame.meta.size)
        buf.putInt(frame.payload.size)
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read == -1) {
                throw EOFException("读取二进制帧体时流提前结束（已读 $offset/${target.size} 字节）")
            }
            if (read == 0) continue
            offset += read
        }
    }
}
