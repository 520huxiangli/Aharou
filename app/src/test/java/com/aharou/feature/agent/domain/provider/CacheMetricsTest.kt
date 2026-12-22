package com.aharou.feature.agent.domain.provider

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CacheMetricsTest {
    @Test
    fun anthropicAddsDisjointInputReadAndWriteExactlyOnce() {
        val total = anthropicTotalInputTokens(50, 120, 30)
        assertEquals(200, total)
        assertEquals(60.0, cacheHitRatePercent(total.toLong(), 120, 30)!!, 0.0)
        assertEquals(50, anthropicTotalInputTokens(50, null, null))
        assertEquals(0, anthropicTotalInputTokens(Int.MAX_VALUE, 1, 0))
        assertEquals(0, anthropicTotalInputTokens(-1, 120, 30))
    }

    @Test
    fun responsesDetailsAlreadyBelongToInput() {
        val usage = parseResponsesUsage(JsonParser.parseString(
            """{"input_tokens":15000,"input_tokens_details":{"cached_tokens":12000,"cache_write_tokens":3000}}"""
        ).asJsonObject)
        assertEquals(ResponsesUsage(15_000, 0, 12_000, 3_000), usage)
        assertEquals(80.0, usage.hitRate()!!, 0.0)
    }

    @Test
    fun incompatibleGatewayCannotInflateReportedInputOrFakeFullHits() {
        val usage = parseResponsesUsage(JsonParser.parseString(
            """{"input_tokens":100,"input_tokens_details":{"cached_tokens":90,"cache_write_tokens":30}}"""
        ).asJsonObject)
        assertEquals(ResponsesUsage(100, 0, 90, 30), usage)
        assertNull(usage.hitRate())
    }

    @Test
    fun messageProjectionChecksWritesWithoutChangingBillingCounts() {
        val raw = AIResponse("ok", inputTokens = 100, cachedInputTokens = 90, cacheCreationTokens = 30)
        assertEquals(-1, raw.messageCachedInputTokens())
        assertEquals(90, raw.cachedInputTokens)
        assertEquals(30, raw.cacheCreationTokens)
        assertEquals(90, raw.copy(cacheCreationTokens = 10).messageCachedInputTokens())
        assertEquals(-1, raw.copy(cacheCreationTokens = -1).messageCachedInputTokens())
        assertEquals(-1, raw.copy(cachedInputTokens = 0, cacheCreationTokens = 101).messageCachedInputTokens())
        assertEquals(0, AIResponse("").messageCachedInputTokens())
    }

    @Test
    fun geminiInteractionsCachedTokensArePartOfThePrompt() {
        val usage = parseInteractionsUsage(JsonParser.parseString(
            """{"total_input_tokens":100,"total_cached_tokens":70,"total_thought_tokens":15}"""
        ).asJsonObject)
        assertEquals(70.0, cacheHitRatePercent(usage.inputTokens.toLong(), usage.cachedInputTokens.toLong())!!, 0.0)
    }

    @Test
    fun invalidTotalsAreUnknownButZeroAndFullHitsAreMeasured() {
        assertNull(cacheHitRatePercent(0, 0))
        assertNull(cacheHitRatePercent(-1, 0))
        assertNull(cacheHitRatePercent(10, -1))
        assertNull(cacheHitRatePercent(10, 0, -1))
        assertNull(cacheHitRatePercent(10, 11))
        assertNull(cacheHitRatePercent(Long.MAX_VALUE, Long.MAX_VALUE, 1))
        assertEquals(0.0, cacheHitRatePercent(10, 0, 10)!!, 0.0)
        assertEquals(100.0, cacheHitRatePercent(10, 10)!!, 0.0)
    }

    private fun ResponsesUsage.hitRate() =
        cacheHitRatePercent(inputTokens.toLong(), cachedInputTokens.toLong(), cacheCreationTokens.toLong())
}
