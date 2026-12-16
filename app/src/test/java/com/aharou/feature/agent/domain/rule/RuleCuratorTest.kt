package com.aharou.feature.agent.domain.rule

import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.OneShotProviderFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuleCuratorTest {
    @get:Rule val tmp = TemporaryFolder()
    private val factory = mockk<OneShotProviderFactory>()
    private val provider = mockk<AIProvider>()
    private val prompts = mockk<PromptFileResolver>()

    private fun curator(duringGeneration: () -> Unit = {}): RuleCurator {
        coEvery { factory.create(null) } returns provider
        every { prompts.resolve(any()) } returns "test"
        coEvery { provider.complete(any(), any(), any()) } answers {
            check(!Thread.holdsLock(RuleFiles))
            duringGeneration()
            AIResponse("""{"main":"updated","fragments":[{"name":"new.md","content":"merged"}]}""")
        }
        return RuleCurator(factory, prompts)
    }

    @Test
    fun changesDuringGenerationAbortBeforeBackupOrWrite() = runBlocking {
        for (change in listOf("main", "priority", "deleteMain", "fragment", "add", "delete", "rename")) {
            val dir = tmp.newFolder(change)
            val main = File(dir, "CLAUDE.md").apply { writeText("original\r\n") }
            val folder = File(dir, "rules.d").apply { mkdir() }
            val part = File(folder, "part.md").apply { writeText("part\n") }
            lateinit var userFiles: RuleSnapshot
            val result = curator {
                when (change) {
                    "main" -> main.writeText("original\n")
                    "priority" -> File(dir, "AGENTS.md").writeBytes(main.readBytes())
                    "deleteMain" -> check(main.delete())
                    "fragment" -> part.writeText("part \n")
                    "add" -> File(folder, "added.md").writeText("new")
                    "delete" -> check(part.delete())
                    "rename" -> check(part.renameTo(File(folder, "renamed.md")))
                }
                userFiles = RuleFiles.snapshot(dir)
            }.curate(dir)
            assertFalse(change, result.changed)
            assertTrue(change, userFiles.matches(RuleFiles.snapshot(dir)))
            assertFalse(change, File(dir, ".aharou").exists())
        }
    }

    @Test
    fun unreadableFragmentListDoesNotMeanEmpty() = runBlocking {
        val main = tmp.newFile("rules.md").apply { writeText("original") }
        tmp.newFile("rules.d")
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("original", main.readText())
        coVerify(exactly = 0) { factory.create(any()) }
    }

    @Test
    fun preservesFallbackPriorityAndBacksUpOriginalBytes() = runBlocking {
        val main = tmp.newFile("CLAUDE.md").apply { writeText("original\r\n") }
        val lower = tmp.newFile("rules.md").apply { writeText("lower") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("part  \r\n") }
        val result = curator().curate(tmp.root)
        assertTrue(result.changed)
        val backup = File(requireNotNull(result.backupDir))
        assertArrayEquals("original\r\n".toByteArray(), File(backup, "CLAUDE.md").readBytes())
        assertArrayEquals("part  \r\n".toByteArray(), File(backup, "rules.d/part.md").readBytes())
        assertEquals("updated\n", main.readText())
        assertEquals("lower", lower.readText())
        assertFalse(File(tmp.root, "AGENTS.md").exists())
        assertFalse(part.exists())
        assertEquals("merged\n", File(folder, "new.md").readText())
    }

    @Test
    fun failedBackupLeavesAllFilesInPlace() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("main") }
        val part = File(tmp.newFolder("rules.d"), "part.md").apply { writeText("part") }
        tmp.newFile(".aharou")
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("main", main.readText())
        assertEquals("part", part.readText())
    }

    @Test
    fun blockedDestinationRestoresMainAfterPartialWrite() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("original\r\n") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("part") }
        val blocker = File(folder, "new.md").apply { mkdir() }
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("original\r\n", main.readText())
        assertEquals("part", part.readText())
        assertTrue(blocker.isDirectory)
        assertEquals(setOf(part, blocker), folder.listFiles()!!.toSet())
    }
}
