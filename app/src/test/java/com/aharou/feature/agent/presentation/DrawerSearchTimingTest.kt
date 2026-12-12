package com.aharou.feature.agent.presentation

import androidx.lifecycle.viewModelScope
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.WorkspaceSearchEngine
import com.aharou.feature.workspace.domain.WorkspaceSearchResult
import com.aharou.feature.workspace.domain.model.Workspace
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DrawerSearchTimingTest {
    private val current = MutableStateFlow<Workspace?>(Workspace("a", "/a"))
    private val workspaces = mockk<WorkspaceRepository>().also { repository ->
        every { repository.current } returns current
    }

    @Test
    fun workspaceChangeInvalidatesPreviousResultAndRepeatsQuery() = runTest {
        val engine = mockk<WorkspaceSearchEngine>()
        coEvery { engine.search("a.b") } returns WorkspaceSearchResult(emptyList(), false, "rg")
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val model = FileSearchViewModel(engine, workspaces)
            try {
                model.updateQuery("a.b")
                advanceTimeBy(301)
                val previous = model.state.value
                assertEquals("/a", previous.workspacePath)
                assertTrue(model.isCurrent(previous) && !previous.loading)
                assertTrue(model.isCurrent(previous.copy()))
                current.value = Workspace("b", "/b")
                assertTrue(!model.isCurrent(previous))
                runCurrent()
                assertTrue(model.state.value.loading)
                advanceTimeBy(301)
                assertEquals("/b", model.state.value.workspacePath)
                assertTrue(!model.state.value.loading)
                coVerify(exactly = 2) { engine.search("a.b") }
            } finally {
                model.viewModelScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chatUpdatesBeforeDebounceAndClearingSkipsSearch() = runTest {
        val messages = mockk<MessagePersistenceUseCase>()
        val controller = ChatSearchController(messages)
        val state = controller.state(MutableStateFlow("workspace"), backgroundScope)
        controller.updateQuery("first")
        runCurrent()
        assertEquals(ChatSearchState(query = "first", loading = true), state.value)
        advanceTimeBy(299)
        controller.updateQuery("second")
        runCurrent()
        assertEquals(ChatSearchState(query = "second", loading = true), state.value)
        advanceTimeBy(299)
        controller.clear()
        runCurrent()
        assertEquals(ChatSearchState(), state.value)
        advanceTimeBy(301)
        coVerify(exactly = 0) { messages.searchInWorkspace(any(), any(), any()) }
    }

    @Test
    fun filesOnlyStartLatestSearchAndClearCancelsWithoutDebounce() = runTest {
        val engine = mockk<WorkspaceSearchEngine>()
        val started = mutableListOf<String>()
        var cancelled = false
        coEvery { engine.search(any()) } coAnswers {
            started.add(firstArg<String>())
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val model = FileSearchViewModel(engine, workspaces)
            try {
                model.updateQuery("first")
                runCurrent()
                advanceTimeBy(299)
                model.updateQuery("second")
                runCurrent()
                advanceTimeBy(299)
                runCurrent()
                assertTrue(started.isEmpty())
                advanceTimeBy(1)
                runCurrent()
                assertEquals(listOf("second"), started)
                model.clear()
                runCurrent()
                assertTrue(cancelled)
                assertEquals(FileSearchState(), model.state.value)
            } finally {
                model.viewModelScope.cancel()
                runCurrent()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
