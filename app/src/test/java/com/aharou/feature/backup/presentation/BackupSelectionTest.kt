package com.aharou.feature.backup.presentation

import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.backup.data.BackupTargetRepository
import com.aharou.feature.backup.domain.BackupManager
import com.aharou.feature.backup.domain.BackupOptions
import com.aharou.feature.backup.domain.ImportPreview
import com.aharou.feature.backup.domain.ProviderConflict
import com.aharou.feature.backup.domain.ProviderConflictStrategy
import com.aharou.feature.backup.domain.RestoreStats
import com.aharou.feature.backup.domain.WorkspaceBackupMeta
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BackupSelectionTest {
    @get:Rule val folder = TemporaryFolder()
    private val manager = mockk<BackupManager>(relaxUnitFun = true)
    private lateinit var model: BackupViewModel

    @Before
    fun setUp() {
        val targets = mockk<BackupTargetRepository>()
        every { targets.targets } returns flowOf(emptyList())
        Dispatchers.setMain(Dispatchers.Unconfined)
        model = BackupViewModel(ApplicationProvider.getApplicationContext<Application>(), manager, targets, mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private suspend fun awaitResult(): BackupState = withTimeout(5000) {
        model.state.first { it !is BackupState.Working }
    }

    private suspend fun restore(workspaces: List<WorkspaceBackupMeta>, selected: Set<String>, expected: Set<String>?) {
        val strategy = ProviderConflictStrategy.KEEP_LOCAL
        val preview = ImportPreview(workspaces, listOf(ProviderConflict("local", "Local")))
        coEvery { manager.previewImport(any(), null, false) } returns Result.success(preview)
        coEvery { manager.import(any(), null, expected, strategy, false) } returns Result.success(RestoreStats())
        model.import(Uri.fromFile(folder.newFile()), "")
        assertTrue(awaitResult() is BackupState.WorkspaceSelection)
        model.confirmImportSelection(selected, strategy)
        assertTrue(awaitResult() is BackupState.ImportSuccess)
        coVerify(exactly = 1) { manager.import(any(), null, expected, strategy, false) }
    }

    @Test
    fun conflictWithoutWorkspaceChoicesDoesNotFilterProjectMemory() = runBlocking {
        restore(emptyList(), emptySet(), null)
    }

    @Test
    fun explicitSelectionIsPreserved() = runBlocking {
        restore(listOf(WorkspaceBackupMeta("a", 1), WorkspaceBackupMeta("b", 2)), setOf("b"), setOf("b"))
    }

    @Test
    fun failedCloseIsAnExportError() = runBlocking {
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                throw IOException("close failed")
            }
        }
        model.export("", BackupOptions(), output)
        assertEquals(BackupState.Error("close failed"), awaitResult())
    }
}
