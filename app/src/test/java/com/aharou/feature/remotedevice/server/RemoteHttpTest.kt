package com.aharou.feature.remotedevice.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteHttpTest {
    private val request = "POST /mcp HTTP/1.1\r\n"

    @Test
    fun bothReadersRejectOversizedLinesAndIncompleteHeads() {
        val oversized = "x".repeat(16 * 1024 + 1)
        for (text in listOf(
            "GET /$oversized HTTP/1.1\r\n\r\n",
            "${request}X: $oversized\r\n\r\n",
            "${request}Host: local\r\n",
            "${request}Host: local"
        )) {
            assertNull(readHttpHead(text.byteInputStream()))
            assertNull(readHttpRequest(text.byteInputStream(), 1024))
        }
    }

    @Test
    fun countsRepeatedHeadersBeforeMerging() {
        val headers = "X: 1\r\n".repeat(256)
        assertNotNull(readHttpHead("$request$headers\r\n".byteInputStream()))
        assertNull(readHttpHead("$request${headers}X: 2\r\n\r\n".byteInputStream()))
    }

    @Test
    fun byteLimitIncludesRequestAndTerminatingLineButNotBody() {
        val prefix = request + "Content-Length: 1\r\n" + ("X: " + "x".repeat(10000) + "\r\n").repeat(6) + "Y: "
        val head = prefix.padEnd(64 * 1024 - 4, 'x') + "\r\n\r\n"
        val input = "${head}a".byteInputStream()
        assertEquals(1L, readHttpHead(input)?.contentLength)
        assertEquals('a'.code, input.read())
        assertNull(readHttpHead("${head.dropLast(4)}x\r\n\r\n".byteInputStream()))
    }
}
