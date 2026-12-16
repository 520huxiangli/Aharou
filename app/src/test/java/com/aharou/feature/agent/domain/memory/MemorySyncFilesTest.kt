package com.aharou.feature.agent.domain.memory

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class MemorySyncFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun interruptedPublicationKeepsOriginalAndRemovesTemporaryFile() {
        val target = temporary.newFile("entry.md").apply { writeText("old") }
        val files = MemorySyncFiles()
        val bytes = "replacement".toByteArray()
        assertThrows(IOException::class.java) {
            files.atomicWrite(target, bytes) {
                val pending = temporary.root.listFiles()!!.single { it.name.endsWith(".tmp") }
                assertArrayEquals(bytes, pending.readBytes())
                assertEquals("old", target.readText())
                throw IOException("interrupted")
            }
        }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), temporary.root.listFiles()!!.toList())
        val source = temporary.newFile("source.md").apply { writeBytes(bytes) }
        files.atomicCopy(source, target, MemorySyncFiles.hash(bytes))
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(setOf(source, target), temporary.root.listFiles()!!.toSet())
    }

    @Test
    fun sourceChangedAfterScanDoesNotReplaceDestination() {
        val source = temporary.newFile("input.md").apply { writeText("before") }
        val target = temporary.newFile("destination.md").apply { writeText("keep") }
        val files = MemorySyncFiles()
        val expected = requireNotNull(files.fingerprint(source))
        source.writeBytes(ByteArray(150_000) { it.toByte() })
        assertThrows(IOException::class.java) { files.atomicCopy(source, target, expected) }
        assertEquals("keep", target.readText())
        files.atomicCopy(source, target, MemorySyncFiles.hash(source.readBytes()))
        assertArrayEquals(source.readBytes(), target.readBytes())
    }

    @Test
    fun missingTargetOnlyAppearsAfterFullContentWasWritten() {
        val target = File(temporary.root, "nested/facts.json")
        val bytes = "[]".toByteArray()
        MemorySyncFiles().atomicWrite(target, bytes) { assertFalse(target.exists()) }
        assertArrayEquals(bytes, target.readBytes())
    }
}
