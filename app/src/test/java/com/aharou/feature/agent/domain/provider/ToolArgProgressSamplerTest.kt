package com.aharou.feature.agent.domain.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolArgProgressSamplerTest {

    @Test
    fun `interleaved calls retain separate counts before and after declaration`() {
        val sampler = ToolArgProgressSampler()
        assertNull(sampler.append("a", "x".repeat(1023), 0L))
        sampler.declare("b", "edit")
        assertNull(sampler.append("b", "\n".repeat(9), 1L))
        sampler.declare("a", "write")
        assertEquals(AIStreamChunk.ToolCallArgumentProgress("write", 1024, 0), sampler.append("a", "中", 2L))
        assertEquals(AIStreamChunk.ToolCallArgumentProgress("edit", 10, 10), sampler.append("b", "\n", 3L))
        assertNull(sampler.append("a", "x".repeat(1023), 4L))
        assertEquals(AIStreamChunk.ToolCallArgumentProgress("write", 2048, 0), sampler.append("a", "y", 5L))
    }

    @Test
    fun `escaped newline across chunks counts once for both input modes`() {
        val sampler = ToolArgProgressSampler()
        val throttle = ToolArgProgressThrottle()
        val args = StringBuilder()
        sampler.declare("a", "write")
        for (piece in listOf("\n".repeat(8), "\\n", "\\", "")) {
            assertNull(sampler.append("a", piece, 0L))
            assertNull(throttle.sample("write", args.append(piece), 0L))
        }
        val expected = AIStreamChunk.ToolCallArgumentProgress("write", 12, 10)
        assertEquals(expected, sampler.append("a", "n", 1L))
        assertEquals(expected, throttle.sample("write", args.append('n'), 1L))
        assertNull(throttle.sample("write", args, 900L))
    }

    @Test
    fun `time threshold starts with first named sample and requires growth`() {
        val sampler = ToolArgProgressSampler()
        assertNull(sampler.append("a", "\\", 0L))
        sampler.declare("a", "write")
        assertNull(sampler.append("a", "n", 1000L))
        assertNull(sampler.append("a", "x", 1799L))
        assertEquals(AIStreamChunk.ToolCallArgumentProgress("write", 4, 1), sampler.append("a", "y", 1800L))
        assertNull(sampler.append("a", "", 2600L))
        assertEquals(AIStreamChunk.ToolCallArgumentProgress("write", 5, 1), sampler.append("a", "z", 2601L))
    }
}
