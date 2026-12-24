package com.aharou.feature.agent.domain.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisabledBuiltinToolsTest {
    @Test
    fun onlyActiveWholeToolDenialsRemoveOptionalBuiltins() {
        val deny = PermissionRule("Bash", PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        val rules = listOf(
            deny, deny.copy(toolName = "writeFile", expiresAt = 10L),
            deny.copy(toolName = "terminal", pattern = "build"),
            deny.copy(toolName = "search", decision = PermissionDecision.ALLOW),
            deny.copy(toolName = "editFile", decision = PermissionDecision.GATE),
            deny.copy(toolName = "mcp__test__status"), deny.copy(toolName = "plugin__test__echo"),
            deny.copy(toolName = "readFile"), deny.copy(toolName = "planMode"), deny.copy(toolName = "tool_search")
        )
        assertTrue(DisabledBuiltinTools.names(emptyList()).isEmpty())
        assertEquals(setOf("Bash"), DisabledBuiltinTools.names(rules, now = 11L))
        assertEquals(setOf("Bash", "writeFile"), DisabledBuiltinTools.names(rules, now = 9L))
    }
}
