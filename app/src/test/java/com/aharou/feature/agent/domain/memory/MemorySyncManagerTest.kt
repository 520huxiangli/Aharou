package com.aharou.feature.agent.domain.memory

import com.aharou.core.memory.AharouMemoryStore
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MemorySyncManagerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val settings = mockk<MemorySyncSettings>(relaxUnitFun = true) {
        every { repoUrl } returns "fixture"
        every { branch } returns "main"
    }
    private val commands = mutableListOf<String>()
    private lateinit var local: File
    private lateinit var repo: File

    @Before
    fun setup() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        local = temporary.newFolder("local")
        repo = temporary.newFolder("memory-repo", "global")
    }

    @After
    fun cleanup() = unmockkObject(FileLogger)

    private fun sync(root: File = local, respond: (String) -> CommandResult? = { null }): MemorySyncOutcome {
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncWithExit(any(), null, any()) } answers {
            val full = firstArg<String>().substringAfter(" && ")
            val redirect = " > '/root/.aharou/"
            val command = full.substringBeforeLast(redirect)
            commands += command
            val result = respond(command) ?: CommandResult("", 0)
            if (full == command) {
                result
            } else {
                val name = full.substringAfterLast(redirect).removeSuffix("'")
                assertTrue(name.startsWith(".memory-git-") && '/' !in name)
                val data = File(temporary.root, name)
                assertTrue(data.isFile)
                data.writeText(result.output)
                result.copy(output = "[本次执行排队 3000ms]\n")
            }
        }
        val store = mockk<AharouMemoryStore> { every { dir } returns root }
        val workspaceRepository = mockk<WorkspaceRepository> {
            every { workspaces } returns MutableStateFlow(emptyList())
        }
        val installer = mockk<ContainerInstaller> { every { aharouDir } returns temporary.root }
        val manager = MemorySyncManager(engine, settings, store, workspaceRepository, installer, unusedModeHolder = null)
        val outcome = runBlocking { manager.sync() }
        assertFalse(temporary.root.listFiles()!!.any { it.name.startsWith(".memory-git-") })
        return outcome
    }

    private fun assertFailed(outcome: MemorySyncOutcome) {
        assertFalse(outcome.message, outcome.success)
        verify(exactly = 0) { settings.lastSyncAt = any() }
        assertFalse(commands.any { it.startsWith("git push") })
    }

    @Test
    fun collectionFailureDoesNotDeleteCommitOrDistribute() {
        val original = File(local, "note.md").apply { writeText("mine") }
        val blocked = File(repo, "note.md").apply { mkdir() }
        val prior = File(blocked, "prior.md").apply { writeText("old") }
        val result = sync()
        assertFailed(result)
        assertTrue(result.failedWrites.single().startsWith("global/note.md"))
        assertEquals("mine", original.readText())
        assertEquals("old", prior.readText())
        assertTrue(commands.isEmpty())
    }

    @Test
    fun unreadableNestedDirectoryNeverBecomesAnEmptySnapshot() {
        val blocked = object : File(local, "nested") {
            override fun listFiles(): Array<File>? = null
        }
        assertTrue(blocked.mkdir())
        val root = object : File(local.path) {
            override fun listFiles(): Array<File> = arrayOf(blocked)
        }
        val prior = File(repo, "nested/prior.md").apply {
            parentFile!!.mkdirs()
            writeText("old")
        }
        val result = sync(root)
        assertFailed(result)
        assertTrue(result.failedWrites.single().contains("nested"))
        assertEquals("old", prior.readText())
        assertTrue(commands.isEmpty())
    }

    @Test
    fun missingRootCanReceiveFilesButCannotPropagateDeletes() {
        val root = File(temporary.root, "new-device")
        File(repo, "first.md").writeText("remote")
        val result = sync(root) { command ->
            if (command.startsWith("git ls-remote")) CommandResult("ref\trefs/heads/main", 0) else null
        }
        assertTrue(result.message, result.success)
        assertTrue(result.pendingDeletions.isEmpty())
        assertEquals("remote", File(root, "first.md").readText())
        assertFalse(commands.any { " commit " in it })
        verify(exactly = 1) { settings.lastSyncAt = any() }
    }

    @Test
    fun completeScanStillPropagatesDeletionAndKeepsLocalChanges() {
        val removed = File(repo, "removed.md").apply { writeText("old") }
        val changed = File(repo, "changed.md").apply { writeText("base") }
        val localChange = File(local, "changed.md").apply { writeText("mine") }
        val result = sync { command ->
            if (command.startsWith("git ls-remote")) {
                assertFalse(removed.exists())
                assertEquals("mine", changed.readText())
                changed.writeText("remote")
            }
            null
        }
        assertTrue(result.message, result.success)
        assertEquals(listOf("global/changed.md"), result.collectedFiles)
        assertEquals(1, result.localKept)
        assertEquals("mine", localChange.readText())
        assertFalse(removed.exists())
    }

    @Test
    fun editsCreationsAndDeletesDuringNetworkWaitSurviveDistribution() {
        for (name in listOf("edited", "deleted", "unchanged")) {
            File(local, "$name.md").writeText("base")
            File(repo, "$name.md").writeText("base")
        }
        val result = sync { command ->
            if (command.startsWith("git ls-remote")) {
                File(local, "edited.md").writeText("mine")
                File(local, "added.md").writeText("new")
                assertTrue(File(local, "deleted.md").delete())
                for (name in listOf("edited", "deleted", "added", "unchanged")) {
                    File(repo, "$name.md").writeText("remote")
                }
            }
            null
        }
        assertTrue(result.message, result.success)
        assertEquals(3, result.localKept)
        assertEquals("mine", File(local, "edited.md").readText())
        assertEquals("new", File(local, "added.md").readText())
        assertFalse(File(local, "deleted.md").exists())
        assertEquals("remote", File(local, "unchanged.md").readText())
    }

    @Test
    fun failedDistributionDoesNotRecordSuccessfulSync() {
        val result = sync { command ->
            if (command.startsWith("git ls-remote")) {
                File(repo, "note.md").writeText("remote")
                File(local, "note.md").mkdir()
            }
            null
        }
        assertFailed(result)
        assertTrue(result.failedWrites.single().startsWith("global/note.md"))
        assertTrue(File(local, "note.md").isDirectory)
    }

    @Test
    fun failedCommitIsNotTreatedAsCleanIndex() {
        File(local, "note.md").writeText("mine")
        val result = sync { command ->
            when {
                command.startsWith("git diff --cached") -> CommandResult("", 1)
                " commit " in command -> CommandResult("failed hook", 1)
                else -> null
            }
        }
        assertFailed(result)
        assertTrue(result.message.contains("failed hook"))
        assertEquals(listOf("global/note.md"), result.collectedFiles)
        assertEquals("mine", File(repo, "note.md").readText())
        assertFalse(commands.any { it.startsWith("git ls-remote") })
    }

    @Test
    fun malformedRemoteHeadDoesNotBecomeAnEmptyRemote() {
        val result = sync { command ->
            if (command.startsWith("git ls-remote")) CommandResult("partial", 0) else null
        }
        assertFailed(result)
        assertFalse(commands.any { it.startsWith("git fetch") })
    }

    @Test
    fun remoteTreeKeepsLastRecordAfterLongListing() {
        File(local, "note.md").writeText("mine")
        File(repo, "last.md").writeText("old")
        val listing = (1..5_000).joinToString("") { "projects/demo/entry-$it.md\u0000" } + "global/last.md\u0000"
        val result = sync { command ->
            when {
                command.startsWith("git ls-remote") -> CommandResult("remote123\trefs/heads/main", 0)
                command.contains("ls-tree") -> CommandResult(listing, 0)
                else -> null
            }
        }
        assertTrue(result.message, result.success)
        assertTrue(commands.any { it.startsWith("git ls-tree -r -z") })
        assertTrue(result.pendingDeletions.isEmpty())
    }

    private val remoteStage = "100644 ${"a".repeat(40)} 2\tglobal/note.md\u0000"
    private val localStage = "100644 ${"b".repeat(40)} 3\tglobal/note.md\u0000"

    private fun conflict(
        index: CommandResult = CommandResult(remoteStage + localStage, 0),
        blob: CommandResult = CommandResult("remote", 0),
        continued: CommandResult = CommandResult("", 0),
        localDeleted: Boolean = false,
        concurrent: Boolean = false,
    ): MemorySyncOutcome {
        if (!localDeleted) File(local, "note.md").writeText("mine")
        val repoNote = File(repo, "note.md").apply { writeText("mine") }
        val marker = File(temporary.root, "memory-repo/.git/rebase-merge")
        val result = sync { command ->
            when {
                command.startsWith("git ls-remote") -> CommandResult("remote123\trefs/heads/main", 0)
                command.contains("ls-tree") -> CommandResult("global/note.md\u0000", 0)
                command.contains(" rebase ") && command.contains("remote123") -> {
                    marker.mkdirs()
                    CommandResult("CONFLICT", 1)
                }
                command == "git ls-files --unmerged -z" -> index
                command == "git cat-file blob ':2:global/note.md'" -> blob
                command.contains("rebase --continue") -> {
                    marker.deleteRecursively()
                    continued
                }
                command == "git rebase --abort" -> {
                    marker.deleteRecursively()
                    CommandResult("", 0)
                }
                command.contains("checkout --ours") -> {
                    repoNote.writeText(blob.output)
                    if (concurrent) File(local, "note.md").writeText("recreated")
                    CommandResult("", 0)
                }
                command.contains("checkout --theirs") -> {
                    repoNote.writeText("mine")
                    CommandResult("", 0)
                }
                else -> null
            }
        }
        assertFalse(marker.exists())
        return result
    }

    @Test
    fun conflictKeepsLongLineAndFinalBytesWithoutQueueNotice() {
        val remoteContent = "远端".repeat(40_000) + "\n最后一行"
        val result = conflict(blob = CommandResult(remoteContent, 0))
        assertTrue(result.message, result.success)
        assertEquals(1, result.conflicts)
        assertTrue(result.message.contains("其中 1 条保留本机版本，远端版本已存进 archive/"))
        assertFalse(result.message.contains("单边冲突"))
        val archived = File(repo, "archive/remote-note.md").readText()
        assertTrue(archived.contains("pending: true"))
        assertEquals(remoteContent, archived.substringAfter("\n---\n"))
        assertTrue(File(local, "note.md").readText().contains("pending: true"))
    }

    @Test
    fun missingRemoteStageSkipsOnlyTheRemoteArchive() {
        val result = conflict(index = CommandResult(localStage, 0))
        assertTrue(result.message, result.success)
        assertTrue(result.message.contains("单边冲突 1 条"))
        assertFalse(result.message.contains("archive/"))
        assertFalse(commands.any { it.startsWith("git cat-file") })
        assertFalse(File(repo, "archive/remote-note.md").exists())
        val kept = requireNotNull(MemoryParser.parse(File(local, "note.md"), MemoryScope.GLOBAL))
        assertTrue(kept.pending)
        assertEquals("mine", kept.content)
    }

    @Test
    fun localDeletionAndRemoteModificationRestorePendingRemote() {
        val result = conflict(index = CommandResult(remoteStage, 0), localDeleted = true)
        assertTrue(result.message, result.success)
        assertEquals(1, result.conflicts)
        assertTrue(result.message.contains("单边冲突 1 条"))
        assertFalse(result.message.contains("archive/"))
        val restored = requireNotNull(MemoryParser.parse(File(local, "note.md"), MemoryScope.GLOBAL))
        assertTrue(restored.pending)
        assertFalse(isLocalSideConflict(restored))
        assertEquals("remote", restored.content)
        assertTrue(commands.none { it == "git rebase --abort" })
    }

    @Test
    fun restoredPendingRemoteDoesNotReuseAnotherDevicesLocalMarker() {
        val date = "2026-12-22"
        val text = MemoryParser.format("note", "summary ${MemoryConflictSide.LOCAL.marker(date)}",
            "remote", MemoryType.IDENTITY, pending = true).replace("\n", "\r\n")
        val result = conflict(index = CommandResult(remoteStage, 0), blob = CommandResult(text, 0), localDeleted = true)
        assertTrue(result.message, result.success)
        val restored = requireNotNull(MemoryParser.parse(File(local, "note.md"), MemoryScope.GLOBAL))
        assertTrue(restored.pending)
        assertFalse(isLocalSideConflict(restored))
        assertEquals("summary ${MemoryConflictSide.REMOTE.marker(date)}", restored.description)
        assertEquals("remote", restored.content)
    }

    @Test
    fun localRecreationWhileResolvingDeletionIsKept() {
        val result = conflict(index = CommandResult(remoteStage, 0), localDeleted = true, concurrent = true)
        assertTrue(result.message, result.success)
        assertEquals("recreated", File(local, "note.md").readText())
        assertTrue(File(repo, "note.md").readText().contains("pending: true"))
    }

    @Test
    fun truncatedIndexStopsBeforeCheckout() {
        assertFailed(conflict(index = CommandResult(localStage, 0, outputTruncated = true)))
        assertTrue("git rebase --abort" in commands)
        assertFalse(commands.any { "checkout --theirs" in it })
    }

    @Test
    fun incompleteIndexRecordCannotHideRemoteStage() {
        assertFailed(conflict(index = CommandResult(localStage + remoteStage.dropLast(1), 0)))
        assertTrue("git rebase --abort" in commands)
        assertFalse(commands.any { "checkout --theirs" in it })
    }

    @Test
    fun blobTimeoutCannotBeMistakenForRemoteDeletion() {
        assertFailed(conflict(blob = CommandResult("partial", null)))
        assertTrue("git rebase --abort" in commands)
        assertFalse(commands.any { "checkout --theirs" in it })
        assertEquals("mine", File(local, "note.md").readText())
        assertFalse(File(repo, "archive/remote-note.md").exists())
    }

    @Test
    fun nonzeroBlobExitStopsBeforeCheckout() {
        assertFailed(conflict(blob = CommandResult("failure", 128)))
        assertTrue("git rebase --abort" in commands)
        assertFalse(commands.any { "checkout --theirs" in it })
    }

    @Test
    fun failedContinueCannotFallThroughToPush() {
        assertFailed(conflict(continued = CommandResult("failure", 1)))
    }

    @Test
    fun failedIndexCheckStopsBeforeCommit() {
        val result = sync { command ->
            if (command.startsWith("git diff --cached")) CommandResult("index unavailable", 128) else null
        }
        assertFailed(result)
        assertTrue(result.message.contains("index unavailable"))
        assertFalse(commands.any { " commit " in it })
    }
}
