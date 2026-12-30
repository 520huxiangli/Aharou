package com.aharou.feature.backup.presentation

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.aharou.R
import com.aharou.feature.backup.data.BackupRunHistoryStore
import com.aharou.feature.backup.data.BackupTargetRepository
import com.aharou.feature.backup.domain.BackupManager
import com.aharou.feature.backup.domain.remote.BackupRemoteStorage
import com.aharou.feature.backup.domain.remote.BackupTarget
import com.aharou.feature.backup.domain.remote.RemoteBackup
import com.aharou.feature.backup.domain.remote.RemoteStorageErrorKind
import com.aharou.feature.backup.domain.remote.RemoteStorageException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NetworkBackupTest {
    private val manager = mockk<BackupManager>(relaxUnitFun = true)
    private val storage = mockk<BackupRemoteStorage>()
    private val history = mockk<BackupRunHistoryStore>(relaxed = true)
    private val old = RemoteBackup("old", 1, 0)
    private val other = RemoteBackup("other", 2, 0)
    private val error = RemoteStorageException(RemoteStorageErrorKind.NETWORK, "offline")
    private lateinit var model: BackupViewModel

    @Before
    fun setUp() {
        val targets = mockk<BackupTargetRepository>()
        every { targets.targets } returns flowOf(emptyList())
        coEvery { targets.getTarget(any()) } answers { BackupTarget(id = firstArg()) }
        every { targets.storageFor(any()) } returns storage
        Dispatchers.setMain(Dispatchers.Unconfined)
        model = BackupViewModel(ApplicationProvider.getApplicationContext<Application>(), manager, targets, history)
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) runBlocking {
            withTimeout(5000) { model.viewModelScope.coroutineContext.job.cancelAndJoin() }
        }
        Dispatchers.resetMain()
    }

    private fun stagingFiles() = ApplicationProvider.getApplicationContext<Application>().cacheDir
        .listFiles().orEmpty().filter { it.name.startsWith("netbackup") }.toSet()

    private suspend fun listReady() = withTimeout(5000) {
        model.networkState.filterIsInstance<NetworkBackupState.RemoteList>().first { !it.busy }
    }

    @Test
    fun failedExportRemovesPartialFileBeforeReporting() = runBlocking {
        val before = stagingFiles()
        coEvery { manager.export(any(), any(), any(), any()) } coAnswers {
            assertEquals(1, (stagingFiles() - before).size)
            throw IOException("export")
        }
        model.uploadToTarget("a", "test")
        val result = withTimeout(5000) { model.networkState.filterIsInstance<NetworkBackupState.Notice>().first() }
        assertTrue(result.isError)
        assertEquals(before, stagingFiles())
        coVerify(exactly = 0) { storage.upload(any(), any()) }
    }

    @Test
    fun failedUploadRemovesFileAndReportsNetworkFailure() = runBlocking {
        val before = stagingFiles()
        coEvery { storage.upload(any(), any()) } returns Result.failure(error)
        model.uploadToTarget("a", "test")
        val notice = withTimeout(5000) { model.networkState.filterIsInstance<NetworkBackupState.Notice>().first() }
        assertEquals(NetworkBackupState.Notice(R.string.backup_net_error_network, true), notice)
        assertEquals(before, stagingFiles())
    }

    @Test
    fun cancellingInFlightUploadRemovesFileWithoutRecordingFailure() = runBlocking {
        val before = stagingFiles()
        val started = CompletableDeferred<Unit>()
        coEvery { storage.upload(any(), any()) } coAnswers {
            started.complete(Unit)
            awaitCancellation()
        }
        model.uploadToTarget("a", "test")
        withTimeout(5000) { started.await() }
        assertEquals(1, (stagingFiles() - before).size)
        withTimeout(5000) { model.viewModelScope.coroutineContext.job.cancelAndJoin() }
        assertEquals(before, stagingFiles())
        assertEquals(NetworkBackupState.Idle, model.networkState.value)
        coVerify(exactly = 0) { history.append(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun wrappedCancellationIsNotAnUploadFailure() = runBlocking {
        val before = stagingFiles()
        val cancelled = RemoteStorageException(RemoteStorageErrorKind.UNKNOWN, "cancelled", CancellationException())
        coEvery { storage.upload(any(), any()) } returns Result.failure(cancelled)
        model.uploadToTarget("a", "test")
        withTimeout(5000) { model.networkState.first { it !is NetworkBackupState.Working } }
        assertEquals(NetworkBackupState.Idle, model.networkState.value)
        assertEquals(before, stagingFiles())
        coVerify(exactly = 0) { history.append(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun sameTargetKeepsItemsAndShowsFailureEvenAfterDeletion() = runBlocking {
        coEvery { storage.list() } returns Result.success(listOf(old, other))
        model.loadRemoteBackups("a")
        val original = listReady()
        val response = CompletableDeferred<Result<List<RemoteBackup>>>()
        coEvery { storage.list() } coAnswers { response.await() }
        model.loadRemoteBackups("a")
        assertEquals(original.copy(busy = true), model.networkState.value)
        response.complete(Result.failure(error))
        val failed = original.copy(errorRes = R.string.backup_net_error_network)
        assertEquals(failed, listReady())
        coEvery { storage.delete(old.name) } returns Result.success(Unit)
        model.deleteRemoteBackup("a", old.name)
        assertEquals(failed.copy(items = listOf(other)), listReady())
        coEvery { storage.list() } returns Result.success(listOf(other))
        model.loadRemoteBackups("a")
        assertEquals(original.copy(items = listOf(other)), listReady())
    }

    @Test
    fun lateRefreshCannotRestoreDismissedOrReplacedList() = runBlocking {
        coEvery { storage.list() } returns Result.success(listOf(old))
        model.loadRemoteBackups("a")
        val original = listReady()
        for (dismiss in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { storage.list() } coAnswers {
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    release.await()
                    Result.success(listOf(old))
                }
            }
            val parent = model.viewModelScope.coroutineContext.job
            val existing = parent.children.toSet()
            model.loadRemoteBackups(original.targetId)
            val pending = parent.children.filterNot { it in existing }.toList()
            try {
                withTimeout(5000) { entered.await() }
                assertEquals(1, pending.size)
                if (dismiss) {
                    model.dismissNetworkState()
                } else {
                    coEvery { storage.list() } returns Result.success(listOf(other))
                    model.loadRemoteBackups("b")
                    assertEquals("b", listReady().targetId)
                }
            } finally {
                release.complete(Unit)
                withTimeout(5000) { pending.forEach { it.join() } }
            }
            if (dismiss) {
                assertEquals(NetworkBackupState.Idle, model.networkState.value)
            } else {
                assertEquals(original.copy(targetId = "b", items = listOf(other)), model.networkState.value)
            }
        }
    }

    @Test
    fun postDeleteRefreshDoesNotReinsertStaleRemoteEntry() = runBlocking {
        coEvery { storage.list() } returns Result.success(listOf(old, other))
        coEvery { storage.delete(old.name) } returns Result.success(Unit)
        model.loadRemoteBackups("a")
        val initial = listReady()
        model.deleteRemoteBackup("a", old.name)
        assertEquals(initial.copy(items = listOf(other)), listReady())
    }
}
