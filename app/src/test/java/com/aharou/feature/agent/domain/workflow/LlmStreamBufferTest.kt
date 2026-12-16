package com.aharou.feature.agent.domain.workflow

import com.aharou.core.privacy.OutboundMasker
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmStreamBufferTest {
    @Test fun interleavedChannelsKeepTheirOwnTailsAndFlushOnlyOnce() = runTest {
        val masker = OutboundMasker.create()
        val text = LlmStreamBuffer(masker, reasoning = false)
        val thought = LlmStreamBuffer(masker, reasoning = true)
        val events = mutableListOf<AgentEvent>()
        val send: suspend (AgentEvent) -> Unit = { events.add(it) }
        text.append("body{{SEC", send)
        thought.append("reason", send)
        text.finishText()
        thought.finishText()
        text.flushPending(send)
        thought.flushPending(send)
        val sent = events.size
        text.finishText()
        text.flushPending(send)
        assertEquals(sent, events.size)
        assertEquals("body{{SEC", events.filterIsInstance<AgentEvent.AssistantDelta>().last().accumulated)
        assertEquals("reason", events.filterIsInstance<AgentEvent.ReasoningDelta>().last().accumulated)
    }

    @Test fun retryDropsTextAndUnfinishedTail() = runTest {
        val text = LlmStreamBuffer(OutboundMasker.create(), reasoning = false)
        text.append("old{{SEC") { }
        text.reset()
        assertTrue(text.isEmpty())
        text.flushPending { error("old delta after reset") }
        text.append("fresh") { }
        text.finishText()
        assertEquals("fresh", text.toString())
    }

    @Test fun samplingCutKeepsOneUnitAndReportsChannel() = runTest {
        val thought = LlmStreamBuffer(null, reasoning = true)
        val events = mutableListOf<AgentEvent>()
        val cut = thought.append("ab".repeat(20)) { events += it }
        assertTrue(cut)
        assertTrue(events.filterIsInstance<AgentEvent.SamplingLoopDetected>().single().inReasoning)
        assertEquals("ab", thought.toString())
    }

    @Test fun previewCannotStartInsideASurrogatePairOrClipTheStoredReply() = runTest {
        val text = LlmStreamBuffer(null, reasoning = false)
        val suffix = "x".repeat(StatefulAgentWorkflow.LIVE_TAIL_CHARS - 1)
        val body = "\uD840\uDC00" + suffix
        val events = mutableListOf<AgentEvent>()
        assertFalse(text.append(body) { events += it })
        text.flushPending { events += it }
        assertEquals(suffix, events.filterIsInstance<AgentEvent.AssistantDelta>().single().accumulated)
        assertEquals(body, text.toString())
    }
}
