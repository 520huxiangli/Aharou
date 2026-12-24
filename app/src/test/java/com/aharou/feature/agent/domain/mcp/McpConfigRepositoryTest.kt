package com.aharou.feature.agent.domain.mcp

import com.aharou.core.watch.FileChangeHub
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpConfigRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val projectPath = "/test/project"
    private val global get() = File(temp.root, "global/mcp.json")
    private val project get() = File(temp.root, "project/mcp.json")
    private val added = McpServerConfig(name = "added", command = "example")

    private fun repository(): McpConfigRepository {
        val installer = mockk<ContainerInstaller>()
        val workspace = mockk<WorkspaceRepository>(relaxed = true)
        val root = mockk<ProjectAharouRoot>()
        val hub = mockk<FileChangeHub>()
        every { installer.aharouDir } returns global.parentFile!!
        every { workspace.currentPath() } returns projectPath
        every { root.forPath(projectPath) } returns project.parentFile!!
        every { hub.watchAicode() } returns emptyFlow()
        every { hub.watchWorkspace(any()) } returns emptyFlow()
        return McpConfigRepository(installer, workspace, root, hub, mockk())
    }

    @Test
    fun corruptedOrPartialFilesAreNotWriteBases() = runTest {
        global.parentFile!!.mkdirs()
        project.parentFile!!.mkdirs()
        val samples = listOf(
            "", "{", "[]", """{"servers":{}}""", """{"mcpServers":[]}""",
            """{"mcpServers":{"ok":{"command":"example"},"broken":{}}}""",
            """{"mcpServers":{"broken":{"command":"example","args":[{}]}}}"""
        ).map { it.toByteArray() } + listOf(byteArrayOf(0xC3.toByte()))
        for (sample in samples) {
            global.writeBytes(sample)
            project.writeBytes(sample)
            val repo = repository()
            repo.getGlobalServers()
            repo.getProjectServers()
            assertFalse(repo.setGlobalServers(emptyList()))
            assertFalse(repo.setProjectServers(emptyList()))
            assertEquals(McpUpdateOutcome.WRITE_FAILED, repo.updateGlobalServers { error("unexpected transform") })
            assertEquals(McpUpdateOutcome.WRITE_FAILED, repo.updateProjectServers(projectPath) { error("unexpected transform") })
            assertArrayEquals(sample, global.readBytes())
            assertArrayEquals(sample, project.readBytes())
        }
    }

    @Test
    fun nonRegularTargetIsNotInitialized() = runTest {
        assertTrue(project.mkdirs())
        val repo = repository()
        assertFalse(repo.setProjectServers(listOf(added)))
        assertTrue(project.isDirectory)
        assertFalse(global.exists())
    }

    @Test
    fun missingConfigCanBeCreatedAndRepairedConfigCanBeEdited() = runTest {
        val repo = repository()
        assertTrue(repo.setGlobalServers(listOf(added)))
        assertEquals(McpUpdateOutcome.OK, repo.updateProjectServers(projectPath) { it + added })
        assertEquals(listOf(added), repo.getGlobalServers())
        project.writeText("{")
        assertEquals(McpUpdateOutcome.WRITE_FAILED, repo.updateProjectServers(projectPath) { emptyList() })
        assertEquals(listOf(added), repo.getProjectServers())
        project.writeText("""{"custom":1,"mcpServers":{"old":{"command":"example","cwd":"test"}}}""")
        assertFalse(repo.setProjectServers(emptyList()))
        assertEquals(McpUpdateOutcome.OK, repo.updateProjectServers(projectPath) { it + added })
        assertEquals(listOf("old", "added"), repo.getProjectServers().map { it.name })
        assertTrue(project.readText().contains("\"custom\""))
        assertTrue(project.readText().contains("\"cwd\""))
    }

    @Test
    fun mixedCommandAndUrlEntryIsNotRewritten() = runTest {
        global.parentFile!!.mkdirs()
        val original = """{"mcpServers":{"mixed":{"command":"example","url":"https://example.test"},"ok":{"command":"example"}}}"""
        global.writeText(original)
        val repo = repository()
        assertEquals(McpUpdateOutcome.WRITE_FAILED, repo.updateGlobalServers { it + added })
        assertEquals(original, global.readText())
    }

    @Test
    fun explicitBackupRestoreCanReplaceInvalidFile() = runTest {
        global.parentFile!!.mkdirs()
        global.writeText("{")
        val repo = repository()
        assertFalse(repo.setGlobalServers(listOf(added)))
        repo.restoreGlobalForBackup(listOf(added)) { file, content -> file.writeText(content) }
        assertEquals(listOf(added), repo.parse(global.readText()))
    }
}
