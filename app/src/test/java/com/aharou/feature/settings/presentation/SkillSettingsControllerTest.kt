package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.domain.skill.SkillConfigRepository
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.agent.domain.skill.market.MarketSkill
import com.aharou.feature.agent.domain.skill.market.SkillInstallData
import com.aharou.feature.agent.domain.skill.market.SkillInstallRoot
import com.aharou.feature.agent.domain.skill.market.SkillInstallSnapshot
import com.aharou.feature.agent.domain.skill.market.SkillMarketRepository
import com.aharou.feature.agent.domain.skill.market.SkillMarketTranslator
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillSettingsControllerTest {
    private val market = mockk<SkillMarketRepository>()
    private val translator = mockk<SkillMarketTranslator>()
    private val config = mockk<SkillConfigRepository>()
    private val first = MarketSkill(
        sourceId = "first", repo = "example/first", branch = "main", isDirectory = true,
        dir = "pdf", name = "pdf", description = "文档", version = "2.0.0"
    )
    private val second = first.copy(sourceId = "second", repo = "example/second")

    private fun controller(snapshot: SkillInstallSnapshot = SkillInstallSnapshot()): SkillSettingsController {
        every { config.changes } returns MutableSharedFlow<Unit>()
        every { market.installLocation() } returns null
        every { market.installSnapshot(null) } returns snapshot
        every { translator.cached() } returns emptyMap()
        return SkillSettingsController(mockk(), mockk(), config, market, translator, mockk(), mockk())
    }

    @Test
    fun latePartialCannotReplaceAnotherSourceOrReopenClosedMarket() = runBlocking {
        val ui = controller()
        val partial = CompletableDeferred<(List<MarketSkill>) -> Unit>()
        coEvery { market.listSkills("first", any(), true) } coAnswers {
            partial.complete(secondArg<(List<MarketSkill>) -> Unit>())
            awaitCancellation()
        }
        val releaseSecond = CompletableDeferred<Unit>()
        coEvery { market.listSkills("second", any(), true) } coAnswers {
            releaseSecond.await()
            SkillMarketRepository.MarketListing(listOf(second))
        }
        try {
            ui.selectMarketSource("first")
            val callback = withTimeout(5000) { partial.await() }
            callback(listOf(first))
            ui.selectMarketSource("second")
            callback(listOf(first))
            assertTrue(ui.marketSkills.value.isEmpty())
            assertTrue(ui.marketLoading.value)
            releaseSecond.complete(Unit)
            withTimeout(5000) { ui.marketLoading.first { !it } }
            callback(listOf(first))
            assertEquals(second, ui.marketSkills.value.single().skill)
            ui.closeSkillMarket()
            callback(listOf(first))
            assertTrue(ui.marketSkills.value.isEmpty())
            assertFalse(ui.marketLoading.value)
        } finally {
            ui.closeSkillMarket()
        }
    }

    @Test
    fun searchDuringEnrichmentUsesLatestQueryAndOneScopedSnapshot() = runBlocking {
        val project = SkillInstallRoot(SkillScope.PROJECT, "local", "/one")
        val snapshot = SkillInstallData().withImported(project, first.copy(version = "1"), listOf("pdf"), 1)
            .snapshot(mapOf(project to setOf("pdf")))
        val ui = controller(snapshot)
        val initial = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val other = first.copy(name = "slide", dir = "slide")
        coEvery { market.listSkills("first", any(), true) } coAnswers {
            secondArg<(List<MarketSkill>) -> Unit>().invoke(listOf(first, other))
            initial.complete(Unit)
            finish.await()
            SkillMarketRepository.MarketListing(listOf(first, other))
        }
        try {
            ui.selectMarketSource("first")
            withTimeout(5000) { initial.await() }
            ui.searchMarket("slide", "")
            ui.searchMarket("pdf", "")
            finish.complete(Unit)
            withTimeout(5000) { ui.marketLoading.first { !it } }
            assertEquals(first, ui.marketSkills.value.single().skill)
            assertFalse(ui.marketSkills.value.single().installed)
            ui.setMarketScope(SkillScope.PROJECT)
            assertTrue(ui.marketSkills.value.single().hasUpdate)
            verify(exactly = 1) { market.installSnapshot(null) }
        } finally {
            ui.closeSkillMarket()
        }
    }

    @Test
    fun lateRepositorySearchCannotReplaceNewerSearch() = runBlocking {
        val ui = controller()
        val started = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        coEvery { market.listFromRepo("slow") } coAnswers {
            currentCoroutineContext()[Job]!!.invokeOnCompletion { returned.complete(Unit) }
            withContext(NonCancellable) {
                started.complete(Unit)
                slow.await()
                SkillMarketRepository.RepoListing(first.repo, first.branch, listOf(first))
            }
        }
        coEvery { market.listFromRepo("fast") } returns SkillMarketRepository.RepoListing(
            second.repo, second.branch, listOf(second)
        )
        try {
            ui.searchMarket("none", "slow")
            withTimeout(5000) { started.await() }
            ui.searchMarket("pdf", "fast")
            withTimeout(5000) { ui.marketLoading.first { !it } }
            slow.complete(Unit)
            withTimeout(5000) { returned.await() }
            assertEquals(second, ui.marketSkills.value.single().skill)
            assertNull(ui.marketAlert.value)
        } finally {
            slow.complete(Unit)
            ui.closeSkillMarket()
        }
    }
}
