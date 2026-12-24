package com.aharou.feature.plugin.presentation

import com.aharou.feature.plugin.domain.PluginToggleRequests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginToggleStateTest {
    private val requests = PluginToggleRequests()

    @Test fun samePluginRejectsRepeatedIntentWhileOthersCanToggle() = runBlocking {
        val finish = CompletableDeferred<Boolean>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            requests.run("sample.a", false) { finish.await() }
        }
        assertEquals(mapOf("sample.a" to false), requests.targets.value)
        assertNull(requests.run("sample.a", true) { error("duplicate action") })
        assertNull(requests.run("sample.a", false) { error("duplicate action") })
        assertEquals(true, requests.run("sample.b", true) {
            assertEquals(mapOf("sample.a" to false, "sample.b" to true), requests.targets.value)
            true
        })
        assertEquals(mapOf("sample.a" to false), requests.targets.value)
        finish.complete(false)
        assertEquals(false, first.await())
        assertTrue(requests.targets.value.isEmpty())
        assertEquals(true, requests.run("sample.a", true) { true })
    }

    @Test fun exceptionsAndCancellationRestoreActualStateAndAllowRetry() = runBlocking {
        val failure = runCatching { requests.run("sample.a", true) { error("failure") } }
        assertTrue(failure.isFailure)
        assertTrue(requests.targets.value.isEmpty())
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            requests.run("sample.a", false) { awaitCancellation() }
        }
        assertEquals(false, requests.targets.value["sample.a"])
        job.cancelAndJoin()
        assertTrue(requests.targets.value.isEmpty())
        assertEquals(true, requests.run("sample.a", true) { true })
    }
}
