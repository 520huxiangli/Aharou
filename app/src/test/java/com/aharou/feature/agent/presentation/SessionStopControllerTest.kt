package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStopControllerTest {
    @Test fun resetWaitsForSessionFinallyAndResourceRelease() = runTest {
        val registry = SessionRunRegistry()
        val events = mockk<SubAgentEventBus>()
        every { events.activeSubSessionIds } returns MutableStateFlow(emptySet<String>())
        val runtime = mockk<TurnRuntimeStateController>(relaxed = true)
        every { runtime.runningToolsOf("session") } returns emptyList()
        val controller = SessionStopController(
            mockk(), registry, runtime, mockk(relaxed = true), mockk(relaxed = true),
            mockk(), mockk(), ToolPermissionManager(), events, mockk()
        )
        val allowExit = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        registry.jobs["session"] = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { allowExit.await() }
                order += "finished"
            }
        }
        val action = launch(start = CoroutineStart.UNDISPATCHED) {
            controller.stopAll(this@runTest) { order += "released" }
            order += "reset"
        }
        try {
            assertTrue(controller.stoppingAll)
            assertFalse(action.isCompleted)
            assertTrue(order.isEmpty())
        } finally {
            allowExit.complete(Unit)
        }
        action.join()
        assertEquals(listOf("finished", "released", "reset"), order)
        assertTrue(registry.jobs.isEmpty())
        assertFalse(controller.stoppingAll)
    }
}
