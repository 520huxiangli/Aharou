package com.aharou.feature.plugin.presentation

import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Call
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperitInstallTest {
    private val state = MutableStateFlow(OperitMarketUiState())
    private val installs = OperitInstall(state)

    @Test
    fun cancelledOwnerCannotPublishOrClearSameItemRetry() {
        val old = Job()
        val retry = Job()
        val oldCall = mockk<Call>(relaxed = true)
        val lateCall = mockk<Call>(relaxed = true)
        val newCall = mockk<Call>(relaxed = true)
        assertTrue(installs.begin("same", old))
        installs.register(old, oldCall)
        installs.cancel()
        assertTrue(old.isCancelled)
        verify(exactly = 1) { oldCall.cancel() }

        assertTrue(installs.begin("same", retry))
        installs.register(retry, newCall)
        installs.progress(retry, 0.3f)
        val expected = state.value
        installs.register(old, lateCall)
        installs.progress(old, 0.9f)
        installs.fail(old, OperitMarketError(OperitMarketErrorCode.DOWNLOAD_FAILED))
        installs.finish(old) { error("旧预览不应提交") }
        installs.finish(old)
        assertEquals(expected, state.value)
        assertTrue(retry.isActive)
        verify(exactly = 1) { lateCall.cancel() }
        verify(exactly = 0) { newCall.cancel() }
        installs.cancel()
        verify(exactly = 1) { newCall.cancel() }
        assertTrue(retry.isCancelled)
        assertNull(state.value.installingId)
        assertNull(state.value.downloadProgress)
    }

    @Test
    fun completedOwnerFinallyCannotClearNextAttempt() {
        val first = Job()
        val retry = Job()
        assertTrue(installs.begin("same", first))
        assertFalse(installs.begin("same", retry))
        installs.fail(first, OperitMarketError(OperitMarketErrorCode.PREVIEW_FAILED))
        assertEquals("same", state.value.installError?.itemId)
        assertTrue(installs.begin("same", retry))
        installs.progress(retry, 0.5f)
        installs.finish(first)
        assertEquals("same", state.value.installingId)
        assertEquals(0.5f, state.value.downloadProgress)
        assertNull(state.value.installError)
        installs.finish(retry)
        assertNull(state.value.installingId)
    }
}
