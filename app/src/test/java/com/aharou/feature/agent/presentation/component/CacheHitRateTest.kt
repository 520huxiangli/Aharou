package com.aharou.feature.agent.presentation.component

import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.messageCachedInputTokens
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 单条消息的缓存命中率展示（[formatCacheHitRate]）。
 */
class CacheHitRateTest {

    @Test
    fun ratio_of_cached_over_total_input() {
        assertEquals("80%", formatCacheHitRate(inputTokens = 1_000, cachedInputTokens = 800))
        assertEquals("50%", formatCacheHitRate(inputTokens = 2_000, cachedInputTokens = 1_000))
    }

    @Test
    fun rounds_to_whole_percent() {
        assertEquals("67%", formatCacheHitRate(inputTokens = 3, cachedInputTokens = 2))
        assertEquals("33%", formatCacheHitRate(inputTokens = 3, cachedInputTokens = 1))
    }

    @Test
    fun invalid_totals_are_unknown_not_full_hits() {
        assertEquals("-", formatCacheHitRate(inputTokens = 100, cachedInputTokens = 5_000))
        assertEquals("-", formatCacheHitRate(inputTokens = 0, cachedInputTokens = 500))
        assertEquals("-", formatCacheHitRate(inputTokens = 100, cachedInputTokens = -1))
        assertEquals("100%", formatCacheHitRate(inputTokens = 100, cachedInputTokens = 100))
    }

    @Test
    fun invalid_step_cannot_be_hidden_by_a_larger_valid_step() {
        val user = AgentUIMessage(id = "u", role = MessageRole.USER, content = "hi", timestamp = 1)
        val step = AgentUIMessage(id = "a", role = MessageRole.ASSISTANT, content = "ok", timestamp = 2,
            inputTokens = 10, cachedInputTokens = 20)
        val end = step.copy(id = "b", timestamp = 3, inputTokens = Int.MAX_VALUE, cachedInputTokens = 1)
        val messages = listOf(user, step, end)
        val usage = computeTurnMessageMetadata(messages, lastTurnFinished = true).turnUsages.getValue("b")
        assertEquals(Int.MAX_VALUE.toLong() + 10, usage.inputTokens)
        assertEquals(true, usage.inconsistentCache)
        assertEquals(usage, computeTurnUsage(messages, lastTurnFinished = true).getValue("b"))
    }

    @Test
    fun writeConflictSurvivesTurnAggregationWithoutSubtractingFromHits() {
        val raw = AIResponse("ok", inputTokens = 100, cachedInputTokens = 90, cacheCreationTokens = 30)
        val user = AgentUIMessage(id = "u", role = MessageRole.USER, content = "hi", timestamp = 1)
        val step = AgentUIMessage(id = "a", role = MessageRole.ASSISTANT, content = raw.content, timestamp = 2,
            inputTokens = raw.inputTokens, cachedInputTokens = raw.messageCachedInputTokens())
        val end = step.copy(id = "b", timestamp = 3, cachedInputTokens = 10)
        val usage = computeTurnUsage(listOf(user, step, end), lastTurnFinished = true).getValue("b")
        assertEquals(true, usage.inconsistentCache)
        assertEquals(10L, usage.cachedInputTokens)
    }

    @Test
    fun no_cache_hit_or_no_usage_shows_nothing() {
        assertNull(formatCacheHitRate(inputTokens = 1_000, cachedInputTokens = 0))
        assertNull(formatCacheHitRate(inputTokens = 0, cachedInputTokens = 0))
    }
}
