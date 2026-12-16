package com.aharou.core.memory

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class AharouMemoryStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store(): AharouMemoryStore {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns temporary.root
        return AharouMemoryStore(context).also { it.dir.mkdirs() }
    }

    @Test
    fun malformedFactsAreNotPartiallyCachedOrReplacedByAppend() {
        val store = store()
        val target = store.file("facts.json")
        val valid = """{"t":1,"src":"local","text":"old"}"""
        for (payload in listOf("", "[$valid,", "[$valid,null]", "[$valid,{}]", "[$valid]trailing")) {
            target.writeText(payload)
            assertTrue(store.readFacts().isEmpty())
            assertFalse(store.appendFact("new"))
            assertEquals(payload, target.readText())
        }
        target.writeText("[$valid]")
        assertTrue(store.appendFact("new"))
        assertEquals(listOf("old", "new"), store.readFacts().map { it.text })
        assertEquals(AharouMemoryStore.FactRecord(1L, "local", "old"), store.readFacts().first())
    }

    @Test
    fun sameSizeCorruptionWithUnchangedTimestampCannotReuseCachedFactsForAppend() {
        val store = store()
        val target = store.file("facts.json")
        assertTrue(store.appendFact("old"))
        val time = Files.getLastModifiedTime(target.toPath())
        val damaged = target.readBytes().apply { this[lastIndex] = ','.code.toByte() }
        target.writeBytes(damaged)
        Files.setLastModifiedTime(target.toPath(), time)
        assertFalse(store.appendFact("new"))
        assertArrayEquals(damaged, target.readBytes())
        assertTrue(store.readFacts().isEmpty())
    }

    @Test
    fun nonFileIsNotTreatedAsMissing() {
        val store = store()
        val target = store.file("facts.json")
        assertTrue(target.mkdir())
        assertTrue(store.readFacts().isEmpty())
        assertFalse(store.appendFact("new"))
        assertTrue(target.isDirectory)
    }
}
