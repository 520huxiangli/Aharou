package com.aharou.core.pure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多 Key 平滑加权轮询、冷却判定与脱敏的裸 JVM 单测。
 */
class ProviderKeySelectionTest {

    @Test
    fun weightedRoundRobinDistributesProportionallyAndSmoothly() {
        val candidates = listOf(
            WeightedKeyCandidate("k1", 1),
            WeightedKeyCandidate("k2", 3)
        )
        val weights = mutableMapOf<String, Long>()
        val picks = (1..40).map { selectWeightedRoundRobin(candidates, weights) }
        assertEquals(10, picks.count { it == "k1" })
        assertEquals(30, picks.count { it == "k2" })
        // 验证每次选择后权重和归零，保持平滑。
        assertEquals(0L, weights.values.sum())
    }

    @Test
    fun cooldownExpiresAtBoundaryAndRemovesEntry() {
        val cooldown = mutableMapOf("p\u0000k1" to 10_000L)
        assertTrue(isKeyCoolingDown(cooldown, "p\u0000k1", 9_999L))
        assertTrue("p\u0000k1" in cooldown)

        assertFalse(isKeyCoolingDown(cooldown, "p\u0000k1", 10_000L))
        assertFalse("p\u0000k1" in cooldown)
        assertFalse(isKeyCoolingDown(cooldown, "p\u0000missing", 10_000L))
    }

    @Test
    fun maskSecretKeyTailOnlyKeepsLastFourChars() {
        assertEquals("****", maskSecretKeyTail(""))
        assertEquals("****", maskSecretKeyTail("abcd"))
        assertEquals("****efgh", maskSecretKeyTail("abcdefgh"))
    }
}
