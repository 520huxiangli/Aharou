package com.aharou.feature.agent.domain.tool.editor

import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.editor.domain.diagnostics.DiagnosticsRunner
import com.aharou.feature.editor.domain.diagnostics.MAX_DIAGNOSTIC_FILE_BYTES
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.FileReadTooLargeException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticsToolSizeTest {
    private val path = "fixture.json"
    private val limit = MAX_DIAGNOSTIC_FILE_BYTES.toLong()
    private val files = mockk<FileAccessProvider>()
    private val runner = mockk<DiagnosticsRunner>()
    private val tool = DiagnosticsTool(runner, files)

    private suspend fun inspect(size: Long) = run {
        every { files.forWorkspace("/project") } returns files
        every { files.exists(path) } returns true
        every { files.fileSize(path) } returns size
        every { runner.isSupported(path) } returns true
        val result = tool.executeWithContext(
            mapOf("path" to JsonPrimitive(path)), AgentContext(null, null, "/project", null)
        ) as ToolResult.Success
        result.data.jsonObject
    }

    @Test fun oversizeSkipsWithoutLoadingContent() = runTest {
        val result = inspect(limit + 1)
        assertEquals(JsonPrimitive(true), result["skipped"])
        assertEquals(JsonPrimitive("FILE_TOO_LARGE"), result["reason"])
        verify(exactly = 0) { files.readBytes(any(), any()) }
        verify(exactly = 0) { files.readFile(any()) }
    }

    @Test fun growthAfterStatStillUsesBoundedRead() = runTest {
        every { files.readBytes(path, limit) } throws FileReadTooLargeException(limit)
        assertEquals(JsonPrimitive(true), inspect(limit)["skipped"])
        verify(exactly = 1) { files.readBytes(path, limit) }
        verify(exactly = 0) { runner.checkJsonText(any()) }
    }
}
