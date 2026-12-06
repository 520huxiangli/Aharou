package com.aharou.feature.agent.domain.suggestion

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SuggestionUseCaseTest {
    private val repository = mockk<SuggestionRepository>()
    private val composer = mockk<SuggestionComposer>()
    private val store = mockk<SuggestionFeedStore>()
    private val stars = mockk<GitHubStars>()
    private val useCase = SuggestionUseCase(repository, composer, store, stars)
    private val session = "test-session"
    private val root = "/fixture/workspace"
    private val key = SuggestionFeedKey(session, root)
    private val feeds = mutableMapOf<SuggestionFeedKey, AboutYouSnapshot>()
    private var material = SuggestionRepository.Material(transcript = "synthetic transcript")
    private var modelCards = emptyList<Suggestion>()

    @Before fun setUp() {
        coEvery { stars.read(any()) } returns null
        coEvery { stars.isCurrent(any(), any()) } returns true
        coEvery { stars.release(any(), any()) } returns ReleaseProbe.Unknown
        coEvery { stars.isAvailable(any()) } returns true
        coEvery { store.read(any()) } answers { feeds[firstArg<SuggestionFeedKey>()] ?: AboutYouSnapshot() }
        coEvery { store.change(any(), any()) } answers {
            val target = firstArg<SuggestionFeedKey>()
            val transform = secondArg<(AboutYouSnapshot) -> AboutYouSnapshot>()
            transform(feeds[target] ?: AboutYouSnapshot()).also { feeds[target] = it }
        }
        every { store.observe(any()) } answers { flowOf(feeds[firstArg<SuggestionFeedKey>()] ?: AboutYouSnapshot()) }
        coEvery { repository.collect(any(), any()) } answers { material }
        every { repository.fallback(any()) } returns emptyList()
        coEvery { composer.compose(any(), any(), any()) } answers { SuggestionComposer.ComposeResult("", modelCards) }
    }

    @Test fun reopeningHistoryAndReplayingOlderOrIdenticalEventsSkipCollectionAndModel() = runTest {
        modelCards = listOf(card("first"))
        val initial = useCase.generate(session, root, revision = 20L)
        assertEquals(1, initial.suggestions.size)
        assertEquals(initial, useCase.observe(session, root).first())
        assertEquals(initial, useCase.generate(session, root))
        assertEquals(initial, useCase.generate(session, root, revision = 20L))
        assertEquals(initial, useCase.generate(session, root, revision = 19L))
        coVerify(exactly = 1) { repository.collect(session, root) }
        coVerify(exactly = 1) { composer.compose(session, any(), any()) }
    }

    @Test fun newerEventWithSameMaterialSkipsModelButChangedMaterialAndManualRefreshRegenerate() = runTest {
        val initial = useCase.generate(session, root, revision = 1L)
        val unchanged = useCase.generate(session, root, revision = 2L)
        assertEquals(2L, unchanged.lastSourceRevision)
        assertEquals(initial.generation, unchanged.generation)
        coVerify(exactly = 1) { composer.compose(session, any(), any()) }

        material = material.copy(transcript = "updated synthetic transcript")
        useCase.generate(session, root, revision = 3L)
        coVerify(exactly = 2) { composer.compose(session, any(), any()) }
        useCase.generate(session, root, force = true)
        coVerify(exactly = 3) { composer.compose(session, any(), any()) }
    }

    @Test fun persistedFeedNamesDistinguishSessionAndWorkspaceEvenWithAmbiguousBoundaries() {
        val keys = listOf(
            SuggestionFeedKey("bc", "/a"), SuggestionFeedKey("c", "/ab"),
            SuggestionFeedKey("c", "/a"), SuggestionFeedKey(null, "/a"), SuggestionFeedKey("", "/a"),
        )
        assertEquals(keys.size, keys.map { it.fileName }.toSet().size)
        assertEquals(keys.first().fileName, SuggestionFeedKey("bc", "/a").fileName)
    }

    @Test fun disabledTargetSkipsEvenForcedGenerationWithoutDisablingOtherTargets() = runTest {
        useCase.setEnabled(session, root, false)
        assertFalse(useCase.generate(session, root, revision = 1L).enabled)
        assertFalse(useCase.generate(session, root, force = true).enabled)
        coVerify(exactly = 0) { repository.collect(any(), any()) }
        coVerify(exactly = 0) { composer.compose(any(), any(), any()) }

        assertTrue(useCase.generate("other-session", root, revision = 1L).enabled)
        assertTrue(useCase.generate(session, "/fixture/other-workspace", revision = 1L).enabled)
        coVerify(exactly = 2) { composer.compose(any(), any(), any()) }
        assertFalse(useCase.observe(session, root).first().enabled)
    }

    @Test fun refreshKeepsOriginalCardTimeAndFeedbackWhenWordingOrWhitespaceChanges() = runTest {
        val artifact = card("open original").copy(artifactPath = "reports/a.md")
        material = material.copy(artifacts = listOf(artifact))
        modelCards = listOf(card("review   result"))
        val first = useCase.generate(session, root)
        assertEquals(2, first.suggestions.size)
        assertTrue(first.suggestions.all { it.createdAt > 0 })
        val noteId = first.suggestions.single { it.artifactPath == null }.id
        val fileId = first.suggestions.single { it.artifactPath != null }.id
        feeds[key] = first.copy(suggestions = first.suggestions.map { it.copy(createdAt = 7L) })
        useCase.feedback(session, root, fileId, -1)
        useCase.feedback(session, root, noteId, 1)

        material = material.copy(artifacts = listOf(artifact.copy(prompt = "open rewritten")))
        modelCards = listOf(card(" review\nresult "), card("different action"))
        val refreshed = useCase.generate(session, root, force = true)
        assertEquals(3, refreshed.suggestions.size)
        val (liked, new, disliked) = refreshed.suggestions
        assertEquals(noteId, liked.id)
        assertEquals(1, liked.feedback)
        assertEquals(7L, liked.createdAt)
        assertEquals(fileId, disliked.id)
        assertEquals(-1, disliked.feedback)
        assertEquals(7L, disliked.createdAt)
        assertEquals("different action", new.prompt)
        assertEquals(0, new.feedback)
        assertTrue(new.createdAt > liked.createdAt)

        val cleared = useCase.feedback(session, root, fileId, 0)
        assertEquals(0, cleared.suggestions.single { it.id == fileId }.feedback)
        assertEquals(1, cleared.suggestions.single { it.id == noteId }.feedback)
    }

    @Test fun publicReleaseChecksAreScopedAndIndependentOfModelGeneration() = runTest {
        val repo = "sample/lib"
        fun release(id: Long) = PublicRelease(ReleaseBaseline(id, id * 1000), "v$id", "https://github.com/$repo/releases/tag/v$id")
        coEvery { stars.release(root, repo) } returnsMany listOf(
            ReleaseProbe.Found(release(1)), ReleaseProbe.Unknown,
            ReleaseProbe.Found(release(2)), ReleaseProbe.Found(release(2)),
        )
        coEvery { stars.read(root) } returns StarredAccount(1L, setOf(repo))
        assertTrue(useCase.generate(session, root, revision = 1).suggestions.isEmpty())
        useCase.generate(session, root)
        useCase.generate(session, root, revision = 1)
        coVerify(exactly = 1) { stars.release(root, repo) }
        assertEquals(1L, useCase.generate(session, root, revision = 2).releaseBaselines[repo]?.id)
        val card = useCase.generate(session, root, revision = 3).suggestions.single()
        assertEquals(release(2).url, card.sourceUrl)
        assertEquals(card, useCase.generate(session, root, revision = 4).suggestions.single())
        coVerify(exactly = 1) { composer.compose(session, any(), any()) }
        useCase.setEnabled(session, root, false)
        useCase.generate(session, root, force = true)
        coVerify(exactly = 4) { stars.release(root, repo) }
        coVerify(exactly = 4) { stars.read(root) }
    }

    @Test fun accountSwitchPartialReadAndUnstarDoNotCarryBaselinesAcrossAccounts() = runTest {
        val repo = "sample/lib"
        val a = StarredAccount(1L, setOf(repo))
        val b = StarredAccount(2L, setOf(repo))
        coEvery { stars.read(root) } returnsMany listOf(a, null, b, b, StarredAccount(2L, emptySet()))
        coEvery { stars.release(root, repo) } answers { ReleaseProbe.Found(PublicRelease(ReleaseBaseline(10, 1000), "v10", "https://github.com/sample/lib/releases/tag/v10")) }
        useCase.generate(session, root, revision = 1)
        assertEquals(1L, useCase.generate(session, root, revision = 2).releaseAccountId)
        coEvery { stars.release(root, repo) } returns ReleaseProbe.Found(PublicRelease(ReleaseBaseline(20, 2000), "v20", "https://github.com/sample/lib/releases/tag/v20"))
        val switched = useCase.generate(session, root, revision = 3)
        assertEquals(2L, switched.releaseAccountId)
        assertTrue(switched.suggestions.isEmpty())
        coEvery { stars.isCurrent(root, b) } returns false
        coEvery { stars.release(root, repo) } returns ReleaseProbe.Found(PublicRelease(ReleaseBaseline(30, 3000), "v30", "https://github.com/sample/lib/releases/tag/v30"))
        assertEquals(20L, useCase.generate(session, root, revision = 4).releaseBaselines[repo]?.id)
        assertTrue(useCase.generate(session, root, revision = 5).releaseBaselines.isEmpty())
    }

    @Test fun repoWithNoReleaseAtFirstScanStillCardsItsFirstRelease() = runTest {
        val repo = "sample/lib"
        val first = ReleaseProbe.Found(PublicRelease(ReleaseBaseline(5, 5000), "v1.0", "https://github.com/$repo/releases/tag/v1.0"))
        coEvery { stars.read(root) } returns StarredAccount(3L, setOf(repo))
        coEvery { stars.release(root, repo) } returnsMany listOf(ReleaseProbe.Empty, ReleaseProbe.Empty, first, first)
        useCase.generate(session, root, revision = 1)
        assertTrue(useCase.generate(session, root, revision = 2).suggestions.isEmpty())
        val snapshot = useCase.generate(session, root, revision = 3)
        val card = snapshot.suggestions.single()
        assertEquals(first.release.url, card.sourceUrl)
        assertTrue(card.title.endsWith("· v1.0"))
        assertTrue(snapshot.releaseEmpty.isEmpty())
    }

    @Test fun dismissRemovesCardAndPreventsItComingBack() = runTest {
        modelCards = listOf(card("dismiss me"))
        val first = useCase.generate(session, root)
        val id = first.suggestions.single().id
        useCase.dismiss(session, root, id, listOf("irrelevant", " ", "already seen"))
        val after = useCase.observe(session, root).first()
        assertTrue(after.suggestions.isEmpty())
        assertEquals(listOf("irrelevant", "already seen"), after.dismissedReasons)
        useCase.generate(session, root, force = true)
        assertTrue(useCase.observe(session, root).first().suggestions.isEmpty())
    }

    @Test fun switchingGithubAccountDropsReleaseCardsFromPreviousAccount() = runTest {
        val repo = "sample/lib"
        fun release(id: Long) = ReleaseProbe.Found(
            PublicRelease(ReleaseBaseline(id, id * 1000), "v$id", "https://github.com/$repo/releases/tag/v$id")
        )
        coEvery { stars.read(root) } returnsMany listOf(
            StarredAccount(1L, setOf(repo)), StarredAccount(1L, setOf(repo)), StarredAccount(2L, setOf(repo)),
        )
        coEvery { stars.release(root, repo) } returnsMany listOf(release(1), release(2), release(3))
        useCase.generate(session, root, revision = 1)
        assertEquals("GitHub Releases", useCase.generate(session, root, revision = 2).suggestions.single().source)
        val switched = useCase.generate(session, root, revision = 3)
        assertTrue(switched.suggestions.isEmpty())
        assertEquals(3L, switched.releaseBaselines[repo]?.id)
    }

    @Test fun openingFeedChecksReleasesAutomaticallyButThrottles() = runTest {
        val repo = "sample/lib"
        coEvery { stars.read(root) } returns StarredAccount(7L, setOf(repo))
        coEvery { stars.release(root, repo) } returns ReleaseProbe.Found(
            PublicRelease(ReleaseBaseline(11, 1100), "v11", "https://github.com/$repo/releases/tag/v11")
        )
        useCase.refreshReleases(session, root)
        val feed = useCase.observe(session, root).first()
        assertEquals(7L, feed.releaseAccountId)
        assertEquals(11L, feed.releaseBaselines[repo]?.id)
        assertTrue(feed.lastReleaseCheckAt > 0)
        useCase.refreshReleases(session, root)
        coVerify(exactly = 1) { stars.read(root) }
        useCase.refreshReleases(session, root, force = true)
        coVerify(exactly = 2) { stars.read(root) }
    }

    @Test fun publicSourceParserAcceptsOnlyCanonicalRepositoryNames() {
        assertEquals("sample/releases", publicRepository("Sample/releases"))
        assertEquals("sample/lib", publicRepository("Sample/lib"))
        for (value in listOf("https://example.org/sample/lib", "https://github.com/sample/lib?key=unused", "../lib", "sample/..")) {
            assertEquals(null, publicRepository(value))
        }
    }

    @Test fun releaseDecodingRejectsDraftsAndUnrelatedSourcePages() {
        val client = PublicReleases()
        val raw = """{"id":9,"tag_name":"v1.2","published_at":"2026-01-02T12:00:00Z","html_url":"https://github.com/sample/lib/releases/tag/v1.2","draft":false,"prerelease":false}"""
        assertEquals(9L, client.decode("sample/lib", raw)?.baseline?.id)
        assertEquals(null, client.decode("other/lib", raw))
        assertEquals(null, client.decode("sample/lib", raw.replace("false", "true")))
        assertEquals(null, client.decode("sample/lib", raw.replace("github.com", "example.org")))
    }

    private fun card(prompt: String) = Suggestion(id = "transient-id", title = "Test", body = "", prompt = prompt, source = "test")
}
