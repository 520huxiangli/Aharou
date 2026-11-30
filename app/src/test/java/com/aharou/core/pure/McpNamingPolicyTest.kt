package com.aharou.core.pure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP server 与工具命名清洗逻辑的裸 JVM 单测。
 */
class McpNamingPolicyTest {

    private val functionCallingRegex = Regex("^[a-zA-Z0-9_-]{1,64}$")

    @Test
    fun serverNameValidationOnlyAcceptsAsciiToken() {
        assertTrue(isValidMcpServerName("github"))
        assertTrue(isValidMcpServerName("my-server_1"))
        assertFalse(isValidMcpServerName(""))
        assertFalse(isValidMcpServerName("my server"))
        assertFalse(isValidMcpServerName("淘宝"))
    }

    @Test
    fun namespacedToolNamePreservesValidAsciiWithinLimit() {
        assertEquals("mcp__github__list-issues", buildMcpNamespacedToolName("github", "list-issues"))
    }

    @Test
    fun nonAsciiCharactersAreSanitized() {
        val name = buildMcpNamespacedToolName("淘宝", "查询仓库")
        assertTrue(functionCallingRegex.matches(name))
        assertTrue(name.startsWith("mcp____"))
    }

    @Test
    fun longNameIsTruncatedWithDeterministicHashSuffix() {
        val first = buildMcpNamespacedToolName("a".repeat(80), "tool_1")
        val second = buildMcpNamespacedToolName("a".repeat(80), "tool_2")
        assertEquals(64, first.length)
        assertEquals(64, second.length)
        assertTrue(functionCallingRegex.matches(first))
        assertTrue(functionCallingRegex.matches(second))
        assertNotEquals(first, second)
    }
}
