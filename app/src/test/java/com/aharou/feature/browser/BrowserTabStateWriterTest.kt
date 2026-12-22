package com.aharou.feature.browser

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserTabStateWriterTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun queuedReadSeesPriorSavesButNotLaterOnes() = runTest {
        val dir = folder.newFolder()
        val writer = BrowserTabStateWriter(backgroundScope, { dir }) { throw it }
        val first = BrowserTabSnapshot(mapOf(0 to "about:blank"), 0)
        val last = BrowserTabSnapshot(mapOf(2 to "about:blank"), 2, 720, 1280)
        writer.save("a", first)
        val earlier = async(start = CoroutineStart.UNDISPATCHED) { writer.load("a") }
        writer.save("b", first)
        writer.save("a", last)
        assertFalse(File(dir, "a.json").exists())
        assertEquals(last, writer.load("a"))
        assertEquals(first, earlier.await())
        assertEquals(first, writer.load("b"))
        assertEquals(setOf("a.json", "b.json"), dir.list().orEmpty().toSet())
    }

    @Test
    fun failedReplacementDoesNotStopQueueOrLeaveTempFile() = runTest {
        val dir = folder.newFolder()
        val failures = mutableListOf<Exception>()
        val writer = BrowserTabStateWriter(backgroundScope, { dir }) { failures.add(it) }
        val target = File(dir, "blocked.json").apply { mkdir() }
        File(target, "keep").writeText("original")
        File(dir, "old.json").writeText("""{"tabURLs":{"1":"about:blank"},"selectedTabId":1}""")
        writer.save("blocked", BrowserTabSnapshot(emptyMap(), 0))
        assertEquals(BrowserTabSnapshot(mapOf(1 to "about:blank"), 1), writer.load("old"))
        assertNull(writer.load("missing"))
        assertEquals(1, failures.size)
        assertEquals("original", File(target, "keep").readText())
        assertFalse(dir.list().orEmpty().any { it.endsWith(".tmp") })
    }
}
