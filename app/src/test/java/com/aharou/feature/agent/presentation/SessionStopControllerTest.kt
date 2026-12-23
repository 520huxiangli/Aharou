package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionStopControllerTest {
    @Test fun resetWaitsForSessionFinallyAndResourceRelease() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val registry = SessionRunRegistry()
            try {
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
                val action: Job
                try {
                    action = launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.stopAll(this@runTest) { order += "released" }
                        order += "reset"
                    }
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
            } finally {
                registry.executionScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
