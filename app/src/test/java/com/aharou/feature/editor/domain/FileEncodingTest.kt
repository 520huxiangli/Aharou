package com.aharou.feature.editor.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/**
 * FileEncoding：字节 → 字符串的编码判定与解码。
 *
 * 覆盖三条优先级规则：BOM 优先、无 BOM 时严格 UTF-8、失败回退 GBK；以及 BOM 被剥除、
 * 空输入、UTF-16 小端/大端字节序等边界。GBK 用例用 GBK 编码器生成输入，验证「这些字节
 * 不是合法 UTF-8，因此必须走 GBK 回退」这条判定确实生效。
 */
class FileEncodingTest {

    private val gbk: Charset = Charset.forName("GBK")

    @Test
    fun decode_emptyBytes_returnsEmptyUtf8() {
        val decoded = FileEncoding.decode(ByteArray(0))
        assertEquals("", decoded.text)
        assertEquals(FileEncoding.UTF_8, decoded.encoding)
    }

    @Test
    fun decode_utf8Bom_stripsBomAndReportsUtf8() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hi".toByteArray(Charsets.UTF_8)
        val decoded = FileEncoding.decode(bytes)
        assertEquals("hi", decoded.text)
        assertEquals(FileEncoding.UTF_8, decoded.encoding)
    }

    @Test
    fun decode_utf8BomOnly_yieldsEmptyText() {
        val decoded = FileEncoding.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        assertEquals("", decoded.text)
        assertEquals(FileEncoding.UTF_8, decoded.encoding)
    }

    @Test
    fun decode_utf16LeBom_decodesAndStripsBom() {
        val decoded = FileEncoding.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41, 0x00))
        assertEquals("A", decoded.text)
        assertEquals(FileEncoding.UTF_16_LE, decoded.encoding)
    }

    @Test
    fun decode_utf16BeBom_decodesAndStripsBom() {
        val decoded = FileEncoding.decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0x00, 0x41))
        assertEquals("A", decoded.text)
        assertEquals(FileEncoding.UTF_16_BE, decoded.encoding)
    }

    @Test
    fun decode_utf16LeBomOnly_yieldsEmptyText() {
        val decoded = FileEncoding.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertEquals("", decoded.text)
        assertEquals(FileEncoding.UTF_16_LE, decoded.encoding)
    }

    @Test
    fun decode_plainAscii_detectedAsUtf8() {
        val decoded = FileEncoding.decode("hello world".toByteArray(Charsets.UTF_8))
        assertEquals("hello world", decoded.text)
        assertEquals(FileEncoding.UTF_8, decoded.encoding)
    }

    @Test
    fun decode_validUtf8Multibyte_detectedAsUtf8() {
        val decoded = FileEncoding.decode("中文测试".toByteArray(Charsets.UTF_8))
        assertEquals("中文测试", decoded.text)
        assertEquals(FileEncoding.UTF_8, decoded.encoding)
    }

    @Test
    fun decode_gbkChinese_fallsBackToGbk() {
        val decoded = FileEncoding.decode("中文测试".toByteArray(gbk))
        assertEquals("中文测试", decoded.text)
        assertEquals(FileEncoding.GBK, decoded.encoding)
    }

    @Test
    fun decode_malformedBomBodyOrIncompleteGbk_neverSubstitutesCharacters() {
        for (bytes in listOf(
            FileEncoding.UTF_8.bom!! + "中文".toByteArray(gbk),
            FileEncoding.UTF_16_LE.bom!! + byteArrayOf(0x41),
            FileEncoding.UTF_16_BE.bom!! + byteArrayOf(0xd8.toByte(), 0x00),
            byteArrayOf(0x81.toByte()),
            byteArrayOf(0xff.toByte(), 0xff.toByte())
        )) {
            assertThrows(CharacterCodingException::class.java) { FileEncoding.decode(bytes) }
        }
    }

    @Test
    fun encode_preservesExactBytesIncludingBomLineEndingsAndLeadingContentMark() {
        for (encoding in FileEncoding.entries) {
            val prefix = encoding.bom ?: byteArrayOf()
            val bytes = prefix + "A中文\r\n".toByteArray(encoding.charset)
            val decoded = FileEncoding.decode(bytes)
            assertEquals(encoding, decoded.encoding)
            assertEquals(encoding.bom != null, decoded.hasBom)
            assertArrayEquals(bytes, decoded.format.encode(decoded.text))
            assertArrayEquals(prefix, decoded.format.encode(""))
        }
        val bytes = "plain".toByteArray()
        assertArrayEquals(bytes, FileEncoding.decode(bytes).format.encode("plain"))
        val doubled = "\uFEFF\uFEFFtitle".toByteArray()
        val decoded = FileEncoding.decode(doubled)
        assertEquals("\uFEFFtitle", decoded.text)
        assertArrayEquals(doubled, decoded.format.encode(decoded.text))
    }

    @Test
    fun encode_unrepresentableCharactersOrMalformedSurrogates_failBeforeWrite() {
        assertThrows(CharacterCodingException::class.java) { TextFileFormat(FileEncoding.GBK).encode("\uD840\uDC00") }
        for (encoding in FileEncoding.entries) {
            assertThrows(CharacterCodingException::class.java) { TextFileFormat(encoding).encode("\uD800") }
        }
        assertThrows(CharacterCodingException::class.java) { TextFileFormat().encode("\uFEFFtext") }
    }

    @Test
    fun displayName_matchesEachEncoding() {
        assertEquals("UTF-8", FileEncoding.UTF_8.displayName)
        assertEquals("UTF-16 LE", FileEncoding.UTF_16_LE.displayName)
        assertEquals("UTF-16 BE", FileEncoding.UTF_16_BE.displayName)
        assertEquals("GBK", FileEncoding.GBK.displayName)
    }

    @Test
    fun bomDefinition_matchesEachEncoding() {
        assertArrayEquals(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), FileEncoding.UTF_8.bom)
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), FileEncoding.UTF_16_LE.bom)
        assertArrayEquals(byteArrayOf(0xFE.toByte(), 0xFF.toByte()), FileEncoding.UTF_16_BE.bom)
        assertNull(FileEncoding.GBK.bom)
    }
}
