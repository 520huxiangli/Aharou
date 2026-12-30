package com.aharou.feature.editor.domain

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/**
 * 文本文件的字符编码检测：把「字节 → 字符串」的编码歧义收敛到单一实现，
 * 供编辑器读文件、Git diff 读工作区文件统一使用。
 *
 * 检测规则（按优先级）：
 * 1. 带 UTF-8 / UTF-16 BOM → 按 BOM 解码（并剥掉 BOM）；
 * 2. 否则严格 UTF-8 解码成功 → UTF-8；
 * 3. 仍失败 → 严格 GBK，不能无损还原时抛 [CharacterCodingException]。
 */
enum class FileEncoding(val charset: Charset, val bom: ByteArray?) {
    UTF_8(Charsets.UTF_8, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())),
    UTF_16_LE(Charsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte())),
    UTF_16_BE(Charsets.UTF_16BE, byteArrayOf(0xFE.toByte(), 0xFF.toByte())),
    GBK(Charset.forName("GBK"), null);

    /** 展示名，供状态栏等 UI 显示。 */
    val displayName: String
        get() = when (this) {
            UTF_8 -> "UTF-8"
            UTF_16_LE -> "UTF-16 LE"
            UTF_16_BE -> "UTF-16 BE"
            GBK -> "GBK"
        }

    companion object {
        /**
         * 检测字节流编码并解码为字符串。空输入返回 UTF-8 空串。
         */
        fun decode(bytes: ByteArray): DecodedText {
            val marked = bomEncoding(bytes)
            if (marked != null) {
                val offset = checkNotNull(marked.bom).size
                val text = marked.charset.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
                return DecodedText(text.toString(), marked, hasBom = true)
            }
            return try {
                DecodedText(UTF_8.charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(), UTF_8)
            } catch (_: CharacterCodingException) {
                val text = GBK.charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                // 部分字符集映射并非一一对应，合法字节也可能在重新编码后变化。
                if (!GBK.charset.newEncoder().encode(CharBuffer.wrap(text)).equals(ByteBuffer.wrap(bytes))) {
                    throw CharacterCodingException()
                }
                DecodedText(text, GBK)
            }
        }

        internal fun bomEncoding(bytes: ByteArray): FileEncoding? = entries.firstOrNull { enc ->
            val bom = enc.bom ?: return@firstOrNull false
            bytes.size >= bom.size && bom.indices.all { bytes[it] == bom[it] }
        }
    }
}

data class DecodedText(val text: String, val encoding: FileEncoding, val hasBom: Boolean = false) {
    val format get() = TextFileFormat(encoding, hasBom)
}

data class TextFileFormat(val encoding: FileEncoding = FileEncoding.UTF_8, val hasBom: Boolean = false) {
    fun encode(text: String): ByteArray {
        val body = encoding.charset.newEncoder().encode(CharBuffer.wrap(text))
        val prefix = if (hasBom) checkNotNull(encoding.bom) else null
        val bytes = ByteArray((prefix?.size ?: 0) + body.remaining())
        prefix?.copyInto(bytes)
        body.get(bytes, prefix?.size ?: 0, body.remaining())
        // GBK 字节可能恰好也是合法 UTF-8；无 BOM 文本开头的 U+FEFF 也会改变下次读取结果。
        if (!hasBom && (encoding == FileEncoding.GBK || text.startsWith('\uFEFF')) &&
            FileEncoding.decode(bytes).text != text
        ) throw CharacterCodingException()
        return bytes
    }
}
