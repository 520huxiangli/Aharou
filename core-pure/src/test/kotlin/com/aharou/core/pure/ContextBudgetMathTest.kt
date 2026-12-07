package com.aharou.core.pure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文 Token 估算、校准及证据片段截断的裸 JVM 单测。
 */
class ContextBudgetMathTest {

    @Test
    fun estimateTokensRoundsUpAndWeightsNonAsciiPerChar() {
        assertEquals(0, estimateTokensFromChars(0))
        assertEquals(1, estimateTokensFromChars(1))
        assertEquals(1, estimateTokensFromChars(4))
        assertEquals(2, estimateTokensFromChars(5))
        assertEquals(100, estimateTextTokensPure("汉".repeat(100)))
        assertEquals(25, estimateTextTokensPure("a".repeat(100)))
        assertEquals(3, estimateTextTokensPure("abcd汉a"))
    }

    @Test
    fun calibrationAnchorsOnBaselineUsageAndAppliesCompactionMarginOnlyWhenUncalibrated() {
        assertEquals(12_000, calibrateEstimatedTokens(22_000, 20_000, 10_000))
        assertEquals(10_000, calibrateEstimatedTokens(18_000, 20_000, 10_000))
        assertEquals(22_000, calibrateEstimatedTokens(22_000, 20_000, 0))

        assertEquals(12_000, compactionTriggerTokens(22_000, 20_000, 10_000))
        assertEquals(11_000, compactionTriggerTokens(10_000, 0, 0))
    }

    @Test
    fun truncateEvidenceExcerptKeepsShortTextAndPreservesHeadAndTailForLongText() {
        assertEquals("short", truncateEvidenceExcerpt("short"))
        val longText = "HEAD-" + "x".repeat(400) + "y".repeat(400) + "-TAIL"
        val excerpt = truncateEvidenceExcerpt(longText)
        assertTrue(excerpt.length <= 500)
        assertTrue(excerpt.startsWith("HEAD-"))
        assertTrue(excerpt.endsWith("-TAIL"))
        assertTrue(excerpt.contains(" … "))
    }
}
