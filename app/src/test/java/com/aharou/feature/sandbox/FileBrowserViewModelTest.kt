package com.aharou.feature.sandbox

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class FileBrowserViewModelTest {
    @get:Rule val temp = TemporaryFolder()
    private val main = StandardTestDispatcher()
    private val io = object : CoroutineDispatcher() {
        val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
    }

    @Before
    fun setUp() = Dispatchers.setMain(main)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun previousResultWaitingForMain_cannotReplaceChildOrResetSort() = runTest(main) {
        val child = temp.newFolder("child")
        temp.newFile("outside")
        temp.newFile("child/a").writeText("longer")
        temp.newFile("child/b")
        val model = FileBrowserViewModel(temp.root, ioDispatcher = io)
        runCurrent()
        io.queue.removeFirst().run()
        model.navigateTo(checkNotNull(FileItem.from(child)))
        runCurrent()
        assertTrue(model.uiState.value.isLoading)
        assertTrue(model.uiState.value.items.isEmpty())
        io.queue.removeFirst().run()
        model.setSort(key = FileSortKey.SIZE, foldersFirst = false)
        runCurrent()
        val state = model.uiState.value
        assertEquals(child.absolutePath, state.currentPath)
        assertEquals(listOf("b", "a"), state.items.map { it.name })
        assertFalse(state.isLoading)
        assertFalse(state.foldersFirst)
        model.setSort(ascending = false)
        assertEquals(listOf("a", "b"), model.uiState.value.items.map { it.name })
    }

    @Test
    fun rapidHiddenToggles_cancelledLoadsFinishingLastCannotReplaceNewItems() = runTest(main) {
        temp.newFile(".hidden")
        temp.newFile("visible")
        val model = FileBrowserViewModel(temp.root, ioDispatcher = io)
        runCurrent()
        model.setShowHidden(true)
        runCurrent()
        model.setShowHidden(false)
        runCurrent()
        io.queue.removeLast().run()
        runCurrent()
        val current = model.uiState.value
        assertFalse(current.showHidden)
        assertEquals(listOf("visible"), current.items.map { it.name })
        while (io.queue.isNotEmpty()) io.queue.removeFirst().run()
        runCurrent()
        assertEquals(current, model.uiState.value)
        model.setShowHidden(true)
        runCurrent()
        io.queue.removeFirst().run()
        runCurrent()
        assertEquals(listOf(".hidden", "visible"), model.uiState.value.items.map { it.name })
    }

    @Test
    fun failedListing_clearsCachedItemsAndDoesNotLeakErrorsAfterBack() = runTest(main) {
        val child = temp.newFolder("child")
        temp.newFile("outside")
        val model = FileBrowserViewModel(temp.root, ioDispatcher = io)
        runCurrent()
        io.queue.removeFirst().run()
        runCurrent()
        model.navigateTo(model.uiState.value.items.single { it.isDirectory })
        runCurrent()
        assertTrue(child.delete())
        io.queue.removeFirst().run()
        runCurrent()
        model.setSort(ascending = false)
        assertTrue(model.uiState.value.items.isEmpty())
        assertNotNull(model.uiState.value.errorMessage)
        assertFalse(model.uiState.value.isLoading)
        assertTrue(model.goBack())
        assertNull(model.uiState.value.errorMessage)
        runCurrent()
        io.queue.removeFirst().run()
        runCurrent()
        assertEquals(listOf("outside"), model.uiState.value.items.map { it.name })
        assertNull(model.uiState.value.errorMessage)
    }
}
