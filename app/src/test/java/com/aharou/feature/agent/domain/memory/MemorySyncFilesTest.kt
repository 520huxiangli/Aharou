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
import java.nio.file.Files

class MemorySyncFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun systemAliasBeforeFilesDirAllowsSyncButNotOtherRoots() {
        val data = temporary.newFolder("data")
        val alias = File(temporary.root, "user")
        Files.createSymbolicLink(alias.toPath(), data.toPath())
        val filesDir = File(alias, "files").apply { mkdir() }
        val target = File(filesDir, "aharou/memory-repo/.gitignore")
        val original = assertThrows(IOException::class.java) { MemorySyncFiles().read(target) }
        assertEquals("symbolic_link", original.message)

        val files = MemorySyncFiles(filesDir)
        val bytes = "*.tmp\n".toByteArray()
        files.atomicWrite(target, bytes)
        assertArrayEquals(bytes, requireNotNull(files.read(target)).bytes)
        assertEquals(MemorySyncFiles.hash(bytes), files.fingerprint(target))
        assertThrows(IOException::class.java) { files.checked(File(alias, "files-other/note.md")) }
        assertThrows(IllegalArgumentException::class.java) { files.checked(filesDir, "../other") }
    }

    @Test
    fun rejectsLinksAtFilesDirAndEveryLevelBelowIt() {
        val external = temporary.newFolder("outside")
        val file = File(external, "note.md").apply { writeText("original") }
        val linkedRoot = File(temporary.root, "linked-root")
        Files.createSymbolicLink(linkedRoot.toPath(), external.toPath())
        val rootFiles = MemorySyncFiles(linkedRoot)
        assertThrows(IOException::class.java) { rootFiles.checked(linkedRoot) }
        assertThrows(IOException::class.java) { rootFiles.read(File(linkedRoot, "note.md")) }

        val filesDir = temporary.newFolder("files")
        val files = MemorySyncFiles(filesDir)
        val linkedDir = File(filesDir, "memory")
        Files.createSymbolicLink(linkedDir.toPath(), external.toPath())
        val linkedFile = File(filesDir, "entry.md")
        Files.createSymbolicLink(linkedFile.toPath(), file.toPath())
        for (target in listOf(File(linkedDir, "note.md"), linkedFile)) {
            assertThrows(IOException::class.java) { files.atomicWrite(target, byteArrayOf()) }
            assertThrows(IOException::class.java) { files.fingerprint(target) }
        }
        assertEquals("original", file.readText())
    }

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
