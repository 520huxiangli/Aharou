package com.aharou.feature.remotedevice.domain

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAiTurnsTest {
    @Test
    fun timeoutKeepsOriginalTurnAliveAndNextTurnWaitsForIt() = runTest {
        val turns = RemoteAiTurns(this)
        val events = mutableListOf<String>()
        assertNull(turns.run("a", 10) { delay(100); events.add("saved"); "first" })
        assertEquals("other", turns.run("b", 10) { events.add("b"); "other" })
        assertEquals("next", turns.run("a", 10) { events.add("next"); "next" })
        assertEquals(listOf("b", "saved", "next"), events)
    }

    @Test
    fun explicitCancellationStopsTheRunningTurn() = runTest {
        val turns = RemoteAiTurns(this)
        val started = CompletableDeferred<Unit>()
        var stopped = false
        val caller = async {
            turns.run("a", 100) {
                started.complete(Unit)
                try { delay(200); "first" } finally { stopped = true }
            }
        }
        started.await()
        caller.cancelAndJoin()
        turns.run("a", 100) { "next" }
        assertTrue(stopped)
    }
}
