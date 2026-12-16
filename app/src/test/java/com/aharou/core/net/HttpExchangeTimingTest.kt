package com.aharou.core.net

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpExchangeTimingTest {
    private val timing = HttpExchangeTiming()

    @Test
    fun `upload ends before header wait and first read is relative to call start`() {
        timing.requestHeadersEnd(3_000_000)
        timing.requestBodyStart(4_000_000)
        timing.requestBodyEnd(7_000_000, 3_000_000_000L)
        timing.responseHeadersEnd(18_000_000)
        timing.responseBodyStart(23_000_000)
        timing.responseBodyEnd(1)
        assertEquals(" uploadMs=3 requestBytes=3000000000 headersWaitMs=11 bodyWaitMs=5 firstBodyMs=22", timing.logFields(1_000_000))
    }

    @Test
    fun `no upload and empty response omit body metrics`() {
        timing.requestHeadersEnd(1_000_000)
        timing.responseHeadersEnd(5_000_000)
        timing.responseBodyStart(5_000_000)
        timing.responseBodyEnd(0)
        assertEquals(" headersWaitMs=4", timing.logFields(0))
    }

    @Test
    fun `failure reports only completed intervals`() {
        timing.requestHeadersEnd(1_000_000)
        timing.requestBodyStart(2_000_000)
        assertEquals("", timing.logFields(0))
        timing.requestBodyEnd(4_000_000, 0)
        assertEquals(" uploadMs=2 requestBytes=0", timing.logFields(0))
        timing.responseHeadersEnd(10_000_000)
        timing.responseBodyStart(12_000_000)
        assertEquals(" uploadMs=2 requestBytes=0 headersWaitMs=6", timing.logFields(0))
    }

    @Test
    fun `only explicitly accepted gzip is reported without logging header values`() {
        for (value in listOf("gzip;q=0", "gzip;q=0.000", "br, *", "x-gzip", "gzip;q=invalid")) {
            timing.responseHeadersEnd(1, listOf(value))
            assertEquals("", timing.logFields(0))
        }
        for (value in listOf("gzip", "br, GZIP; q=0.5", "gzip;q=1.000")) {
            timing.responseHeadersEnd(1, listOf("deflate", value))
            assertEquals(" requestGzipAdvertised=true", timing.logFields(0))
        }
    }

    @Test
    fun `overlapping upload and response do not produce negative wait`() {
        timing.requestBodyStart(1_000_000)
        timing.responseHeadersEnd(2_000_000)
        timing.requestBodyEnd(3_000_000, -1)
        assertEquals(" uploadMs=2", timing.logFields(0))
    }
}
