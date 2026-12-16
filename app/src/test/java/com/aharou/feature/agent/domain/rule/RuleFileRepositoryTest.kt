package com.aharou.feature.agent.domain.rule

import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RuleFileRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun lateCompletionCannotUnregisterReplacementBeforeDelete() = runTest {
        val calls = mutableListOf<File>()
        val queue = RuleCurateQueue(this) { dir ->
            calls.add(dir)
            withContext(NonCancellable) { delay(100) }
        }
        val dir = tmp.newFolder("project")
        val other = tmp.newFolder("other")
        queue.mutate(dir, true) { Unit }
        advanceTimeBy(30_000)
        assertTrue(calls.isEmpty())
        runCurrent()
        assertEquals(listOf(dir.canonicalFile), calls)
        queue.mutate(File(dir, "."), true) { Unit }
        queue.mutate(other, true) { Unit }
        advanceTimeBy(101)
        queue.mutate(dir, false) { Unit }
        advanceUntilIdle()
        assertEquals(listOf(dir.canonicalFile, other.canonicalFile), calls)
    }

    @Test
    fun repeatedSavesAndRenameDebounceFromLastMutation() = runTest {
        var calls = 0
        val queue = RuleCurateQueue(this) { calls++ }
        repeat(3) {
            queue.mutate(tmp.root, true) { Unit }
            advanceTimeBy(29_999)
        }
        assertEquals(0, calls)
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test
    fun renameRefusesExistingTargetAndKeepsNewContentOnSuccess() {
        val repo = RuleFileRepository(mockk(), mockk())
        val folder = tmp.newFolder("rules.d")
        val source = File(folder, "old.md").apply { writeText("old") }
        val conflict = File(folder, "existing.md").apply { writeText("external") }
        assertThrows(IOException::class.java) {
            repo.saveFragment(tmp.root, conflict.name, "edit", source.name)
        }
        assertEquals("old", source.readText())
        assertEquals("external", conflict.readText())
        repo.saveFragment(tmp.root, "new.md", "edit", source.name)
        assertFalse(source.exists())
        assertEquals("edit", repo.readFragment(tmp.root, "new.md"))
        assertTrue(repo.deleteFragment(tmp.root, "new.md"))
        assertEquals(listOf(conflict), folder.listFiles()!!.toList())
    }

    @Test
    fun deletionConflictRollsBackEarlierWritesAndDeletes() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("old") }
        val first = tmp.newFile("a.md").apply { writeText("first") }
        val second = tmp.newFile("b.md").apply { writeText("second") }
        val created = File(tmp.root, "new.md")
        val before = listOf(main, first, second).associateWith { it.readBytes() }
        second.writeText("external")
        assertThrows(IOException::class.java) {
            RuleFiles.applyChanges(before, mapOf(main to "edited".toByteArray(), created to "new".toByteArray()))
        }
        assertEquals("old", main.readText())
        assertEquals("first", first.readText())
        assertEquals("external", second.readText())
        assertFalse(created.exists())
    }

    @Test
    fun rollbackSkipsUserEditsButContinuesRestoringOtherFiles() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("original") }
        val part = tmp.newFile("a.md").apply { writeText("first") }
        val removed = tmp.newFile("b.md").apply { writeText("second") }
        val before = listOf(main, part, removed).associateWith { it.readBytes() }
        val after = mapOf(main to "updated".toByteArray(), part to "merged".toByteArray())
        assertThrows(IOException::class.java) {
            RuleFiles.applyChanges(before, after) {
                part.writeText("user edit")
                removed.writeText("user recreated")
                throw IOException("commit failed")
            }
        }
        assertEquals("original", main.readText())
        assertEquals("user edit", part.readText())
        assertEquals("user recreated", removed.readText())
    }
}
