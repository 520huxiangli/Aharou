package com.aharou.feature.agent.domain.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SseTimingTest {
    @Test
    fun `first line data and output are distinct and never log payloads`() {
        var now = 0L
        val timing = SseTiming { now }
        val head = SseRawHead()
        now = 1_000_000
        assertNull(timing.data(": heartbeat", head))
        assertNull(timing.data("event: metadata", head))
        assertNull(timing.data("data:  ", head))
        now = 3_000_000
        assertEquals("{}", timing.data("data:  {} ", head))
        timing.output(AIStreamChunk.ToolCallArgumentProgress("example", 8, 1))
        now = 12_000_000
        assertEquals("payload", timing.data("data:payload", head))
        now = 14_000_000
        val event = AIStreamChunk.ToolCallDeclared("example")
        assertSame(event, timing.output(event))
        now = 20_000_000
        timing.data(": another heartbeat", head)
        timing.data("data: next", head)
        timing.output(AIStreamChunk.TextDelta("later"))
        assertEquals(" firstLineMs=1 firstDataMs=3 lastDataBeforeOutputMs=12 firstOutputMs=14" +
            " firstKind=tool commentsBeforeOutput=1 dataLinesToOutput=2", timing.fields())
    }

    @Test
    fun `terminal marker is passed through but is not a data event`() {
        val timing = SseTiming { 0L }
        assertEquals("[DONE]", timing.data("data: [DONE]", SseRawHead()))
        assertFalse(timing.fields().contains("firstDataMs="))
        assertFalse(timing.fields().contains("firstOutputMs="))
        timing.output(AIStreamChunk.Final(AIResponse("")))
        assertTrue(timing.fields().contains("firstKind=final"))
    }

    @Test
    fun `each retry gets its own clock and only valid output counts`() {
        val partial = SseTiming { 1L }
        partial.data("data: not-json", SseRawHead())
        assertTrue(partial.fields().contains("firstKind=none"))
        for ((event, name) in listOf(AIStreamChunk.TextDelta("text") to "text",
            AIStreamChunk.ReasoningDelta("thought") to "reasoning")) {
            val timing = SseTiming { 5L }
            timing.output(AIStreamChunk.RequestQueued(1))
            timing.output(AIStreamChunk.RequestStarted)
            assertSame(event, timing.output(event))
            assertEquals(" firstOutputMs=0 firstKind=$name commentsBeforeOutput=0 dataLinesToOutput=0", timing.fields())
        }
    }
}
