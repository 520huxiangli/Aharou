package com.aharou.feature.workspace.domain

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSearchEngineTest {
    @Test
    fun literalMatchAfterChinesePrefixUsesEditorColumn() = runTest {
        val commands = mockk<CommandEngine>()
        val repository = mockk<WorkspaceRepository>()
        every { repository.currentPath() } returns "/project"
        every { repository.usesTree("/project") } returns false
        val output = """
            {"type":"match","data":{"path":{"text":"./sample.txt"},"lines":{"text":"中文a.b\n"},"line_number":4,"submatches":[{"start":6,"end":9}]}}
            {"type":"match","data":{"path":{"text":"./sample.txt"},"lines":{"text":"中文acb\n"},"line_number":5,"submatches":[{"start":6,"end":9}]}}
        """.trimIndent()
        coEvery { commands.runCommandSyncIfReady(any(), "/project", any()) } coAnswers {
            val command = firstArg<String>()
            if (command.startsWith("rg --json")) {
                assertTrue(command.contains("--fixed-strings"))
                CommandResult(output, 0)
            } else {
                CommandResult("./sample.txt", 0)
            }
        }
        mockkObject(FileLogger)
        try {
            every { FileLogger.d(any(), any()) } returns Unit
            val engine = WorkspaceSearchEngine(commands, mockk(), repository)
            val hit = engine.search("a.b").hits.single()
            assertEquals(4, hit.line)
            assertEquals(3, hit.column)
            assertEquals(3, hit.length)
        } finally {
            unmockkObject(FileLogger)
        }
    }
}
