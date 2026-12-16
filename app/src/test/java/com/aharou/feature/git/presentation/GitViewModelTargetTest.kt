package com.aharou.feature.git.presentation

import android.content.Context
import androidx.lifecycle.viewModelScope
import com.aharou.feature.git.domain.GitOperationTarget
import com.aharou.feature.git.domain.GitRepository
import com.aharou.feature.git.domain.PreCommitChecker
import com.aharou.feature.git.domain.model.GitGraph
import com.aharou.feature.git.domain.model.GitStatus
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GitViewModelTargetTest {
    private val root = "/workspace"
    private val first = "$root/a"
    private val second = "$root/b"
    private val third = "$root/c"
    private val repo = mockk<GitRepository>(relaxed = true)
    private val workspace = mockk<WorkspaceRepository>()
    private val context = mockk<Context>(relaxed = true)
    private lateinit var vm: GitViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { workspace.current } returns MutableStateFlow(null)
        every { repo.workspaceRoot() } returns root
        every { repo.currentRepoPath } returns null
        every { repo.notReadyHint() } returns null
        coEvery { repo.discoverRepos() } returns listOf(first, second, third)
        coEvery { repo.listSubdirectories() } returns listOf(first, second, third)
        coEvery { repo.isGitRepo(any()) } returns true
        coEvery { repo.status() } returns GitStatus("main", 0, 0, emptyList(), emptyList(), emptyList())
        coEvery { repo.hasRemote() } returns true
        coEvery { repo.graph(any(), any()) } returns GitGraph.EMPTY
        coEvery { repo.graphAppend(any(), any(), any()) } returns GitGraph.EMPTY
        coEvery { repo.loadAllRefs() } returns GitRepository.AllRefs(emptyList(), emptyList(), emptyMap())
        vm = GitViewModel(repo, context, mockk(), workspace, PreCommitCheckController(repo, context), mockk(relaxed = true), mockk())
    }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun commitUsesDisplayedSelectionNotGlobalRepoPath() = runTest {
        runCurrent()
        val displayed = vm.state.value.target
        assertEquals(first, displayed?.repoPath)
        every { repo.currentRepoPath } returns second
        var captured: GitOperationTarget? = null
        coEvery { repo.commit(any(), any()) } coAnswers {
            captured = currentCoroutineContext()[GitOperationTarget]
            ""
        }
        vm.commit("message")
        runCurrent()
        assertTrue(displayed === captured)
    }

    @Test
    fun lateValidationCannotReplaceMoreRecentSelection() = runTest {
        runCurrent()
        val old = vm.state.value.target
        val validation = CompletableDeferred<Boolean>()
        coEvery { repo.isGitRepo(second) } coAnswers { withContext(NonCancellable) { validation.await() } }
        vm.switchRepo(second)
        runCurrent()
        vm.switchRepo(third)
        runCurrent()
        validation.complete(true)
        runCurrent()
        assertEquals(third, vm.state.value.currentRepo)
        assertFalse(vm.isCurrent(old))
        coVerify(exactly = 1) { repo.isGitRepo(second) }
    }

    @Test
    fun oldPreCheckAndPushProbeCannotPublishOrPushAfterSwitch() = runTest {
        runCurrent()
        val check = CompletableDeferred<PreCommitChecker.Result>()
        val push = CompletableDeferred<Boolean>()
        coEvery { repo.runPreCommitChecks() } coAnswers { check.await() }
        coEvery { repo.isFirstPushOfMaster() } coAnswers { withContext(NonCancellable) { push.await() } }
        var prompted = false
        vm.runPreCommitChecks()
        vm.push { prompted = true }
        runCurrent()
        assertTrue(vm.preCheck.value.running)
        vm.switchRepo(second)
        runCurrent()
        check.complete(PreCommitChecker.Result("old", true, false))
        push.complete(false)
        runCurrent()
        assertEquals(second, vm.state.value.currentRepo)
        assertEquals(PreCommitCheckController.State(), vm.preCheck.value)
        assertFalse(prompted)
        coVerify(exactly = 1) { repo.isFirstPushOfMaster() }
        coVerify(exactly = 0) { repo.push() }
    }

    @Test
    fun oldMasterProbeCannotPromptRenameInNewRepo() = runTest {
        runCurrent()
        val probe = CompletableDeferred<Boolean>()
        coEvery { repo.isFirstPushOfMaster() } coAnswers { withContext(NonCancellable) { probe.await() } }
        var prompted = false
        vm.push { prompted = true }
        runCurrent()
        vm.switchRepo(second)
        runCurrent()
        probe.complete(true)
        runCurrent()
        assertEquals(second, vm.state.value.currentRepo)
        assertFalse(prompted)
        coVerify(exactly = 1) { repo.isFirstPushOfMaster() }
    }

    @Test
    fun oldSnapshotCannotOverwriteNewBranch() = runTest {
        runCurrent()
        val old = CompletableDeferred<GitStatus>()
        coEvery { repo.status() } coAnswers { withContext(NonCancellable) { old.await() } }
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.loading)
        coEvery { repo.status() } returns GitStatus("fresh", 0, 0, emptyList(), emptyList(), emptyList())
        vm.switchRepo(second)
        runCurrent()
        old.complete(GitStatus("stale", 0, 0, emptyList(), emptyList(), emptyList()))
        runCurrent()
        assertEquals(second, vm.state.value.currentRepo)
        assertEquals("fresh", vm.state.value.status?.branch)
    }
}
