package com.aharou.feature.agent.presentation

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ComposerDraftTest {
    private fun controller() = ComposerStateController(
        ApplicationProvider.getApplicationContext<Application>(), mockk()
    )

    @Test
    fun switchingSessionsKeepsLatestDraftForEach() = runTest {
        val model = controller()
        model.updateDraft("a", "old", this)
        runCurrent()
        model.updateDraft("a", "new", this)
        model.updateDraft("b", "second", this)
        advanceUntilIdle()
        val reloaded = controller()
        assertEquals("new", reloaded.draftOf("a"))
        assertEquals("second", reloaded.draftOf("b"))
    }

    @Test
    fun sentAndDeletedDraftsCannotBeWrittenBack() = runTest {
        val model = controller()
        model.updateDraft("deleted", "persisted", this)
        advanceUntilIdle()
        model.updateDraft("sent", "outgoing", this)
        model.updateDraft("deleted", "pending", this)
        runCurrent()
        model.clearDraft("sent")
        model.dropDraft("deleted")
        advanceUntilIdle()
        val reloaded = controller()
        assertEquals("", reloaded.draftOf("sent"))
        assertEquals("", reloaded.draftOf("deleted"))
    }

    @Test
    fun adoptionSurvivesPendingRemovalAndDoesNotReplay() = runTest {
        val model = controller()
        model.updateDraft("a", "", this)
        model.updateDraft(null, "pending", this)
        runCurrent()
        model.adoptPendingDraft("a")
        advanceUntilIdle()
        val reloaded = controller()
        reloaded.adoptPendingDraft("b")
        assertEquals("pending", reloaded.draftOf("a"))
        assertEquals("", reloaded.draftOf("b"))
    }
}
