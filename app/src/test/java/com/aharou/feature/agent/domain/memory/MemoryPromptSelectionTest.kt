package com.aharou.feature.agent.domain.memory

import com.aharou.core.memory.MemoryUsageStore
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MemoryPromptSelectionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val global = mockk<GlobalMemorySource>()
    private val usage = mockk<MemoryUsageStore>(relaxed = true)
    private val mode = mockk<ExecutionModeHolder> {
        every { currentMode() } returns ExecutionMode.LOCAL_PROOT
    }
    private val repository = MemoryRepository(global, mode, mockk(), mockk(), usage)

    private fun note(name: String, description: String = "summary") =
        Memory(name, description, MemoryScope.GLOBAL, content = "body")

    @Test
    fun `relevance outranks frequency and only ties use frequency`() {
        val strong = note("strong").copy(keywords = listOf("quartz"))
        val weak = note("weak", "quartz")
        val unrelated = note("unrelated")
        every { global.listMemories() } returns listOf(weak, unrelated, strong, weak.copy(name = "alpha"))
        every { usage.useCount("GLOBAL", "weak") } returns 50
        every { usage.useCount("GLOBAL", "unrelated") } returns 100
        assertEquals(listOf("strong", "weak", "alpha"),
            repository.listMemoriesForPrompt(null, "QUARTZ").map { it.name })
        assertTrue(repository.listMemoriesForPrompt(null, "nohits").isEmpty())
        assertEquals(4, repository.listMemoriesForPrompt(null, "   ", Int.MAX_VALUE).size)
    }

    @Test
    fun `only confirmed identity and core survive a miss while explicit search sees pending`() {
        val identity = note("anchor").copy(type = MemoryType.IDENTITY)
        val core = note("CORE", "")
        val pending = identity.copy(name = "unresolved", description = "quartz", pending = true)
        val excluded = listOf(pending, note("event", "quartz").copy(type = MemoryType.EVENT),
            note("digest", "quartz").copy(type = MemoryType.DIGEST),
            note("expired", "quartz").copy(expiresAt = 1L))
        every { global.listMemories() } returns excluded + listOf(core, identity)
        for (query in listOf(null, "quartz", "nohits")) {
            assertEquals(setOf(core, identity), repository.listMemoriesForPrompt(null, query).toSet())
        }
        assertTrue(pending in repository.searchMemories("quartz", repository.listMemories(null), 10))
    }

    @Test
    fun `scope precedes quota and shadowing`() {
        val root = tmp.root.absolutePath
        val dir = tmp.newFolder(".aharou", "memory")
        File(dir, "shared.md").writeText(MemoryParser.format("shared", "quartz", "local", MemoryType.IDENTITY))
        val shared = note("shared", "quartz")
        every { global.listMemories() } returns listOf(shared)
        assertEquals(listOf(shared), repository.listMemoriesForPrompt(root, "quartz", 1, MemoryScope.GLOBAL))
        verify(exactly = 0) { mode.currentMode() }
        assertEquals(MemoryScope.PROJECT, repository.listMemoriesForPrompt(root, "quartz", 1, MemoryScope.PROJECT).single().scope)
        verify(exactly = 1) { global.listMemories() }
        assertEquals(MemoryScope.PROJECT, repository.listMemoriesForPrompt(root, "quartz", 1).single().scope)
        assertTrue(repository.listMemoriesForPrompt(null, allowedScope = MemoryScope.PROJECT).isEmpty())
    }

    @Test
    fun `pending project note does not hide confirmed global namesake`() {
        val dir = tmp.newFolder(".aharou", "memory")
        File(dir, "shared.md").writeText(MemoryParser.format("shared", "quartz", "proposal", MemoryType.IDENTITY, pending = true))
        val shared = note("shared", "quartz")
        every { global.listMemories() } returns listOf(shared)
        assertEquals(listOf(shared), repository.listMemoriesForPrompt(tmp.root.absolutePath, "quartz", 1))
        assertTrue(repository.listMemories(tmp.root.absolutePath).single().pending)
    }
}
