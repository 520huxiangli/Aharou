package com.aharou.feature.agent.domain.memory

import com.aharou.core.memory.AharouMemoryStore
import com.aharou.core.memory.MemoryTraceLog
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.prompt.SessionMemoryMode
import com.aharou.feature.agent.domain.prompt.SessionMemoryPolicy
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryAutomaticWriteTest {
    @get:Rule val tmp = TemporaryFolder()
    private val store = mockk<AharouMemoryStore>()
    private val trace = mockk<MemoryTraceLog>(relaxed = true)
    private val scope = MemoryScope.GLOBAL
    private val repository = MemoryRepository(GlobalMemorySource(store), mockk(), mockk(), mockk(), mockk(relaxed = true))
    private val writer = DistilledMemoryWriter(repository, store, trace)
    private val prompts = mockk<PromptFileResolver> { every { resolve(any()) } returns "fixture" }
    private val policy = mockk<SessionMemoryPolicy>()
    private val curator = MemoryCurator(repository, prompts, trace, policy)

    @Before
    fun prepare() {
        every { policy.effectiveMode("fixture-session") } returns SessionMemoryMode.NORMAL
        every { store.dir } returns tmp.root
        mockkObject(FileLogger)
        justRun { FileLogger.i(any(), any()) }
    }

    @After
    fun cleanup() = unmockkObject(FileLogger)

    private fun seed(name: String): Memory {
        assertTrue(repository.saveMemory(name, "quartz", "original", scope, null, MemoryType.FACT,
            keywords = listOf("quartz")))
        return requireNotNull(repository.findMemory(name, null))
    }

    private fun extract(name: String, decision: String = "", pending: Boolean = false) = runBlocking {
        val provider = mockk<AIProvider>()
        val candidate = """[{"name":"$name","description":"quartz","content":"proposal","type":"fact","pending":$pending}]"""
        coEvery { provider.complete(any(), any(), any(), any(), any()) } returnsMany
            listOf(AIResponse(candidate), AIResponse(decision))
        curator.curate(provider, "fixture-session", null, "fixture-transcript")
    }

    @Test
    fun `switch to read only during arbitration blocks late write`() = runBlocking {
        val provider = mockk<AIProvider>()
        val candidate = """[{"name":"late","description":"quartz","content":"proposal"}]"""
        var mode = SessionMemoryMode.NORMAL
        every { policy.effectiveMode("fixture-session") } answers { mode }
        var calls = 0
        coEvery { provider.complete(any(), any(), any(), any(), any()) } answers {
            if (++calls == 1) AIResponse(candidate) else {
                mode = SessionMemoryMode.READ_ONLY
                AIResponse("""{"action":"NEW"}""")
            }
        }
        assertEquals(0, curator.curate(provider, "fixture-session", null, "fixture-transcript"))
        assertEquals(2, calls)
        assertTrue(repository.listMemories(null).isEmpty())
    }

    @Test
    fun `digest writes only in normal mode`() {
        val digest = MemoryDigestWriter(repository, policy)
        for (mode in SessionMemoryMode.entries.filterNot { it == SessionMemoryMode.NORMAL }) {
            every { policy.effectiveMode("fixture-session") } returns mode
            assertEquals(null, digest.writeDigest("summary", "fixture-session"))
        }
        assertTrue(repository.listMemories(null).isEmpty())
        every { policy.effectiveMode("fixture-session") } returns SessionMemoryMode.NORMAL
        assertEquals(MemoryType.DIGEST, digest.writeDigest("summary", "fixture-session")?.type)
    }

    @Test
    fun `confirmed conflict replay preserves metadata and does not count a write`() {
        val original = seed("reference")
        assertEquals(1, extract(original.name))
        val conflict = repository.listMemories(null).single { it.pending }
        assertTrue("conflict:reference" in conflict.keywords)
        verify { trace.record(MemoryTraceLog.SOURCE_CURATOR, MemoryTraceLog.ACTION_CONFLICT,
            conflict.name, "global", any(), "fixture-session") }
        assertEquals(MemoryWriteResult.Success, repository.writeMemory(conflict.name, "reviewed", conflict.content,
            scope, null, pending = false, keywords = listOf("manual"), expectedVersion = conflict.version))
        val reviewed = repository.findMemory(conflict.name, null)
        assertEquals(0, extract(original.name))
        assertEquals(reviewed, repository.findMemory(conflict.name, null))
        assertEquals(original, repository.findMemory(original.name, null))
        assertEquals(2, repository.listMemories(null).size)
    }

    @Test
    fun `destructive merge keeps original plus pending proposal`() {
        val original = seed("reference")
        assertEquals(1, extract("different", """{"action":"MERGE","mergedContent":"replacement"}"""))
        assertEquals(original, repository.findMemory(original.name, null))
        val pending = repository.listMemories(null).single { it.pending }
        assertEquals("proposal", pending.content)
        assertEquals(listOf(original), repository.listMemoriesForPrompt(null, "quartz"))
    }

    @Test
    fun `versioned append remains available`() {
        seed("reference")
        assertEquals(1, extract("different", """{"action":"MERGE","mergedContent":"original\nproposal"}"""))
        val result = repository.listMemories(null).single()
        assertEquals("original\nproposal", result.content)
        assertFalse(result.pending)
    }

    @Test
    fun `explicit pending flag prevents even an append`() {
        val original = seed("reference")
        val append = """{"action":"MERGE","mergedContent":"original\nproposal"}"""
        assertEquals(1, extract("different", append, pending = true))
        assertEquals(original, repository.findMemory(original.name, null))
        assertTrue(requireNotNull(repository.findMemory("different", null)).pending)
    }

    @Test
    fun `pending drafts do not displace confirmed entries at the retention limit`() {
        repeat(DistilledMemoryWriter.MAX_ENTRIES) { index ->
            val name = "蒸馏-note-$index"
            tmp.newFile("$name.md").writeText(MemoryParser.format(name, "summary", "original"))
        }
        val entry = DistilledEntry("蒸馏-note-0", "summary", "draft", MemoryType.FACT, emptyList(), true)
        assertEquals(1, writer.write(listOf(entry)))
        val current = repository.listMemories(null)
        assertEquals(1, current.count { it.pending })
        assertEquals(DistilledMemoryWriter.MAX_ENTRIES, current.count { !it.pending })
    }

    @Test
    fun `pending distillation cannot replace or feed back into confirmed entry`() {
        val original = seed("蒸馏-reference")
        val entry = DistilledEntry(original.name, "quartz", "new value", MemoryType.FACT, listOf("quartz"), true)
        assertEquals(1, writer.write(listOf(entry)))
        assertEquals(0, writer.write(listOf(entry)))
        assertEquals(original, repository.findMemory(original.name, null))
        val draft = repository.listMemories(null).single { it.pending }
        assertTrue("conflict:${original.name}" in draft.keywords)
        assertFalse(requireNotNull(writer.previousEntriesText(1000)).contains(entry.content))
        verify { trace.record(MemoryTraceLog.SOURCE_DISTILLER, MemoryTraceLog.ACTION_CONFLICT,
            draft.name, "global", "${original.name}@${original.version}", null) }
    }
}
