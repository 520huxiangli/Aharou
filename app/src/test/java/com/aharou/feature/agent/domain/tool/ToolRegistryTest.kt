package com.aharou.feature.agent.domain.tool

import com.aharou.feature.agent.domain.model.AgentContext
import dagger.Lazy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolRegistryTest {

    private lateinit var registry: ToolRegistry

    private class FakeAgentTool(
        override val name: String,
        override val description: String = "Test tool description",
        override val parameters: Map<String, ToolParameter> = emptyMap(),
        override val deferredLoading: Boolean = false
    ) : AgentTool() {
        override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
            return ToolResult.Success(JsonPrimitive("Fake tool executed"))
        }
    }

    @Before
    fun setUp() {
        registry = ToolRegistry()
    }

    @Test
    fun registerAndGetTool_success() {
        val tool = FakeAgentTool(name = "test_tool")
        registry.register("test_tool", tool)

        assertTrue(registry.hasTool("test_tool"))
        assertEquals(tool, registry.getTool("test_tool"))
        assertEquals(setOf("test_tool"), registry.getToolNames())
    }

    @Test
    fun unregisterTool_success() {
        val tool = FakeAgentTool(name = "temp_tool")
        registry.register("temp_tool", tool)
        assertTrue(registry.hasTool("temp_tool"))

        registry.unregister("temp_tool")

        assertFalse(registry.hasTool("temp_tool"))
        assertNull(registry.getTool("temp_tool"))
        assertTrue(registry.getToolNames().isEmpty())
    }

    @Test fun searchActivatesOnlyInItsContextAndRetainsDiscovery() = runTest {
        val search = ToolSearchTool(Lazy { registry })
        val ctx = AgentContext(null, null, "/one", null, sessionId = "first")
        val second = ctx.copy(sessionId = "second")
        val tools = listOf(search, FakeAgentTool("base"), FakeAgentTool("mcp__server__alpha", deferredLoading = true),
            FakeAgentTool("mcp__server__zulu", deferredLoading = true))
        tools.forEach { registry.register(it.name, it) }
        suspend fun names(context: AgentContext) = registry.requestTools(tools, context).map { it.name }
        val eager = listOf("base", "tool_search")
        val zulu = "mcp__server__zulu"
        val alpha = "mcp__server__alpha"
        search.executeWithContext(mapOf("query" to JsonPrimitive("zulu")), ctx)
        assertEquals(eager + zulu, names(ctx))
        search.executeWithContext(emptyMap(), ctx)
        assertEquals(eager + zulu + alpha, names(ctx))
        assertEquals(eager, names(second))
        assertEquals(eager, names(ctx.copy(projectRoot = "/two")))
        assertFalse(registry.isActivated(zulu))
        assertFalse(registry.isActivated(zulu, "/one"))
        search.executeWithContext(mapOf("query" to JsonPrimitive("alpha")), second)
        assertEquals(eager + alpha, names(second))
        assertEquals(eager, registry.requestTools(tools.take(2), ctx).map { it.name })
        search.execute(mapOf("query" to JsonPrimitive("zulu")))
        assertTrue(registry.isActivated(zulu))
        assertEquals(eager + alpha, names(second))
        val anonymous = ctx.copy(sessionId = null, inputMessageId = "first")
        registry.withTurn(anonymous) {
            search.executeWithContext(mapOf("query" to JsonPrimitive("alpha")), anonymous)
            assertEquals(eager + alpha, names(anonymous))
            assertEquals(eager, names(anonymous.copy(inputMessageId = "next")))
        }
        assertEquals(eager, names(anonymous))
        assertEquals(eager + zulu + alpha, names(ctx))
    }

    @Test fun scopedOrderSurvivesDuplicatesAndUnregistrationPurgesEveryScope() {
        registry.activate(listOf("a", "b"), "/one")
        registry.activate(listOf("b", "a"), "/one", "sid")
        registry.activate(listOf("a"), "/one", "sid")
        assertTrue(registry.activationOrder("a", "/one") < registry.activationOrder("b", "/one"))
        assertTrue(registry.activationOrder("b", "/one", "sid") < registry.activationOrder("a", "/one", "sid"))
        assertFalse(registry.isActivated("a", "/other"))
        assertFalse(registry.isActivated("a"))
        registry.unregister("a")
        assertFalse(registry.isActivated("a", "/one"))
        assertFalse(registry.isActivated("a", "/one", "sid"))
        assertTrue(registry.isActivated("b", "/one", "sid"))
        registry.releaseSessions(setOf("sid"))
        assertFalse(registry.isActivated("b", "/one", "sid"))
        assertTrue(registry.isActivated("b", "/one"))
    }

    @Test fun cancelledAvailabilityDoesNotActivateOrExposeTools() = runTest {
        val cancelled = kotlinx.coroutines.CancellationException("stopped")
        val candidate = object : AgentTool() {
            override val name = "candidate"
            override val description = "fixture"
            override val parameters = emptyMap<String, ToolParameter>()
            override val deferredLoading = true
            override suspend fun isAvailable(): Boolean = throw cancelled
        }
        val ctx = AgentContext(null, null, "/ws", null, sessionId = "s")
        registry.register(candidate.name, candidate)
        val search = ToolSearchTool(Lazy { registry })
        val discovery = runCatching { search.executeWithContext(emptyMap(), ctx) }.exceptionOrNull()
        org.junit.Assert.assertSame(cancelled, discovery)
        assertFalse(registry.isActivated(candidate.name, "/ws", "s"))
        registry.activateForContext(listOf(candidate.name), ctx)
        val request = runCatching { registry.requestTools(listOf(candidate), ctx) }.exceptionOrNull()
        org.junit.Assert.assertSame(cancelled, request)
    }

    @Test fun guardHistoryReleasedOnlyAfterDeletedSessionsFinish() = runTest {
        val guard = io.mockk.mockk<ToolCallGuard>(relaxed = true)
        val tools = ToolRegistry(guard)
        val ctx = AgentContext(null, null, "/ws", null, sessionId = "active")
        tools.withTurn(ctx.copy(sessionId = "kept")) { }
        tools.withTurn(ctx) {
            tools.withTurn(ctx) { tools.releaseSessions(setOf("idle", "active")) }
            io.mockk.verify(exactly = 1) { guard.clearSession("idle") }
            io.mockk.verify(exactly = 0) { guard.clearSession("active") }
        }
        io.mockk.verify(exactly = 1) { guard.clearSession("active") }
        io.mockk.verify(exactly = 0) { guard.clearSession("kept") }
    }

    @Test fun deletionWaitsForLastTurnAndCleansLateActivationOnCancellation() = runTest {
        val ctx = AgentContext(null, null, "/ws", null, sessionId = "s")
        registry.withTurn(ctx) { registry.activateForContext(listOf("first"), ctx) }
        assertTrue(registry.isActivated("first", "/ws", "s"))
        val failure = runCatching {
            registry.withTurn(ctx) {
                registry.withTurn(ctx.copy(inputMessageId = "other")) {
                    registry.releaseSessions(setOf("s"))
                    registry.unregister("first")
                }
                registry.activateForContext(listOf("late"), ctx)
                assertTrue(registry.isActivated("late", "/ws", "s"))
                throw kotlinx.coroutines.CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertFalse(registry.isActivated("late", "/ws", "s"))
    }

    @Test
    fun getAvailableTools_returnsAllRegisteredTools() {
        val tool1 = FakeAgentTool(name = "tool_1")
        val tool2 = FakeAgentTool(name = "tool_2")

        registry.register("tool_1", tool1)
        registry.register("tool_2", tool2)

        val available = registry.getAvailableTools()
        assertEquals(2, available.size)
        assertTrue(available.contains(tool1))
        assertTrue(available.contains(tool2))
    }
}
