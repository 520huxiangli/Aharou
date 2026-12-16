package com.aharou.feature.git.domain

import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitOperationTargetTest {
    private val root = "/workspace"
    private val target = GitOperationTarget(root, "$root/a")

    @Test
    fun returningToSamePathDoesNotReviveOldDialog() {
        assertTrue(target.isCurrent(target, root))
        assertFalse(target.isCurrent(null, root))
        assertFalse(target.isCurrent(target, "/other"))
        assertFalse(target.isCurrent(GitOperationTarget(root, "$root/b"), root))
        assertFalse(target.isCurrent(GitOperationTarget(root, "$root/a"), root))
    }

    @Test
    fun writesAndChildCoroutinesUseCapturedRepoDespiteSelectionChanges() = runTest {
        val engine = mockk<CommandEngine>()
        val workspace = mockk<WorkspaceRepository>()
        every { workspace.currentPath() } returns root
        val repo = GitRepository(engine, workspace, mockk())
        val paths = mutableListOf<String?>()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            paths.add(invocation.args[1] as String?)
            CommandResult("origin/main", 0)
        }
        repo.setRepoPath("$root/b")
        withContext(target) {
            repo.stage("file")
            repo.setRepoPath(null)
            async { repo.commit("message") }.await()
            repo.pull()
            repo.push()
            repo.createBranch("feature", null, false)
        }
        assertTrue(paths.size >= 5)
        assertTrue(paths.all { it == "$root/a" })
        repo.stageAll()
        assertEquals(root, paths.last())
    }

    @Test
    fun changedWorkspaceDoesNotFallBackToNewRootForSecondCommand() = runTest {
        val engine = mockk<CommandEngine>()
        val workspace = mockk<WorkspaceRepository>()
        var current = root
        every { workspace.currentPath() } answers { current }
        val repo = GitRepository(engine, workspace, mockk())
        val paths = mutableListOf<String?>()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any()) } answers {
            paths.add(invocation.args[1] as String?)
            current = "/other"
            CommandResult("", 0)
        }
        val error = runCatching { withContext(target) { repo.renameMasterToMainAndPush() } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(listOf("$root/a"), paths)
    }
}
