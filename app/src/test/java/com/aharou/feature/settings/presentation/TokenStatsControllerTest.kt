package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.data.local.dao.CallSummary
import com.aharou.feature.agent.data.local.dao.DayCallStats
import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class TokenStatsControllerTest {
    private val midnight = LocalDate.of(2026, 12, 30).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun midnightRefreshesAllQueryStartsWithoutAnInputChange() = runTest {
        for (period in TokenStatsPeriod.entries) {
            val startTime = testScheduler.currentTime
            val windows = tokenStatsWindows(period) {
                midnight - 1000L + testScheduler.currentTime - startTime
            }.take(2).toList()
            assertEquals(1000L, testScheduler.currentTime - startTime)
            assertEquals(period.startMillis(midnight - 1000L), windows.first().start)
            assertEquals(period.startMillis(midnight), windows.last().start)
            assertEquals(midnight, windows.last().now)
        }
    }

    @Test
    fun hourlyTrendAdvancesEvenWithoutAnotherCall() = runTest {
        val firstHour = midnight + 3_600_000L
        val windows = tokenStatsWindows(TokenStatsPeriod.TODAY) {
            firstHour - 500L + testScheduler.currentTime
        }.take(2).toList()
        val index = (midnight + windows.first().offsetMillis) / 3_600_000L
        val calls = listOf(DayCallStats(index, 1, 2, 0, 1, 0, null, null))
        assertEquals(calls, windows.first().padTrend(calls))
        val trend = windows.last().padTrend(calls)
        assertEquals(listOf(index, index + 1), trend.map { it.day })
        assertEquals(0, trend.last().calls)
        assertEquals(midnight, windows.last().start)
    }

    @Test
    fun reopeningRecomputesRollingStartAndAllTimeTrend() = runTest {
        var now = midnight - 1L
        for (period in listOf(TokenStatsPeriod.LAST_7_DAYS, TokenStatsPeriod.LAST_30_DAYS)) {
            val before = tokenStatsWindows(period) { now }.first()
            now += 120_000L
            val after = tokenStatsWindows(period) { now }.first()
            assertEquals(before.start + 120_000L, after.start)
        }
        val window = tokenStatsWindows(TokenStatsPeriod.ALL) { now }.first()
        val today = (now + window.offsetMillis) / 86_400_000L
        val calls = listOf(DayCallStats(today - 1, 1, 2, 0, 1, 0, null, null))
        assertEquals(listOf(today - 1, today), window.padTrend(calls).map { it.day })
    }

    @Test
    fun pageOwnsOnlyOneSubscriptionAndCanRestartIt() = runBlocking {
        val dao = mockk<LlmCallRecordDao>()
        val providers = mockk<AIProviderRepository>()
        val summary = MutableStateFlow(CallSummary(0, 0, 0, 0, 0, 0, null, null))
        every { dao.getSummary(any(), null, null) } returns summary
        every { dao.getDayStats(any(), any(), null, null) } returns flowOf(emptyList())
        every { dao.getModelStats(any(), null, null) } returns flowOf(emptyList())
        every { dao.getProviderStats(any(), null, null) } returns flowOf(emptyList())
        every { dao.getModelProviderCostStats(any(), null, null) } returns flowOf(emptyList())
        every { dao.getCallsCount(any(), null, null) } returns flowOf(0)
        every { dao.getRecentCalls(any(), any(), any(), null, null) } returns flowOf(emptyList())
        every { providers.getAllProviders() } returns flowOf(emptyList())
        val controller = TokenStatsController(dao, mockk(), providers)
        val first = controller.ensureStarted()
        try {
            assertSame(first, controller.ensureStarted())
            withTimeout(5000) { controller.state.first { it.summary != null } }
            assertEquals(1, summary.subscriptionCount.value)
        } finally {
            first.cancelAndJoin()
        }
        assertEquals(0, summary.subscriptionCount.value)
        val second = controller.ensureStarted()
        try {
            assertNotSame(first, second)
            withTimeout(5000) { summary.subscriptionCount.first { it == 1 } }
            assertSame(second, controller.ensureStarted())
        } finally {
            second.cancelAndJoin()
        }
        assertEquals(0, summary.subscriptionCount.value)
    }
}
