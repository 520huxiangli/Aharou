package com.aharou.feature.agent.domain.skill

import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.testutil.TestFileAccessProvider
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillPackageWriterTest {
    @get:Rule val workspace = TemporaryFolder()
    private val provider = TestFileAccessProvider()
    private val root get() = File(workspace.root, "skills")
    private val target get() = File(root, "demo")

    private fun seed() {
        target.mkdirs()
        File(target, "SKILL.md").writeText("previous")
        File(target, "helper.txt").writeText("keep")
    }

    private fun publish(access: FileAccessProvider) = SkillPackageWriter.write(
        access, root.path, "demo", mapOf("SKILL.md" to "next".toByteArray()),
        overwrite = true, existingDirs = emptyMap()
    )

    @Test
    fun failedPublishRestoresPreviousDirectory() {
        seed()
        val failing = object : FileAccessProvider by provider {
            override fun rename(path: String, newPath: String) {
                if (newPath == target.path && "/new/" in path) {
                    assertFalse(target.exists())
                    throw IOException("publish failed")
                }
                provider.rename(path, newPath)
            }
        }

        assertEquals("publish failed", assertThrows(IOException::class.java) { publish(failing) }.message)
        assertEquals("previous", File(target, "SKILL.md").readText())
        assertEquals("keep", File(target, "helper.txt").readText())
        assertEquals(listOf("skills"), workspace.root.list().orEmpty().toList())
    }

    @Test
    fun lostReplyToBackupRenameRestoresPreviousDirectory() {
        seed()
        val failing = object : FileAccessProvider by provider {
            override fun rename(path: String, newPath: String) {
                provider.rename(path, newPath)
                if (path == target.path) throw IOException("connection interrupted")
            }
        }

        assertThrows(IOException::class.java) { publish(failing) }
        assertEquals("previous", File(target, "SKILL.md").readText())
        assertEquals("keep", File(target, "helper.txt").readText())
        assertEquals(listOf("skills"), workspace.root.list().orEmpty().toList())
    }

    @Test
    fun failedRollbackPreservesBackupAndReportsBothFailures() {
        seed()
        var backup = ""
        val failing = object : FileAccessProvider by provider {
            override fun rename(path: String, newPath: String) {
                if (newPath == target.path) {
                    throw IOException(if (path == backup) "restore failed" else "publish failed")
                }
                backup = newPath
                provider.rename(path, newPath)
            }
        }

        val failure = assertThrows(IOException::class.java) { publish(failing) }
        assertEquals("publish failed", failure.cause?.message)
        assertEquals("restore failed", failure.suppressed.single().message)
        assertTrue(failure.message.orEmpty().contains(backup))
        assertEquals("previous", File(backup, "SKILL.md").readText())
        assertEquals("keep", File(backup, "helper.txt").readText())
        assertTrue(SkillDirectoryScanner.scan(provider, root.path, "zh").isEmpty())
    }

    @Test
    fun overwriteDoesNotDisplaceAnotherSkillUsingSameDirectory() {
        seed()
        File(target, "SKILL.md").writeText("---\nname: other\n---\nowned by other")
        assertEquals(SkillImportError.NAME_CONFLICT, publish(provider))
        assertEquals("other", SkillParser.parse(provider, target.path, "zh")?.name)
        assertEquals("keep", File(target, "helper.txt").readText())
    }
}
