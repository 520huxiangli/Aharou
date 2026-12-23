package com.aharou.feature.agent.domain.tool

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WorkspaceFileLockTest {
    @Test fun cancellationWhileWaitingForSecondKeyReleasesOnlyWaitersReferences() = runTest {
        val locks = WorkspaceFileLock()
        locks.withLock("b") {
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) {
                locks.withLock(listOf("b", "a", "a")) { error("unexpected acquisition") }
            }
            assertEquals(2, locks.trackedKeyCount())
            waiter.cancelAndJoin()
            assertEquals(1, locks.trackedKeyCount())
            var entered = false
            val next = launch(start = CoroutineStart.UNDISPATCHED) {
                locks.withLock("b") { entered = true }
            }
            assertFalse(entered)
            next.cancelAndJoin()
        }
        assertEquals(0, locks.trackedKeyCount())
    }
}
