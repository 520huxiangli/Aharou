package com.aharou.feature.settings.presentation

import com.aharou.core.util.FileLogger
import com.aharou.feature.settings.data.remote.UpdateApkDownloader
import com.aharou.feature.settings.data.remote.UpdateCheckResult
import com.aharou.feature.settings.data.remote.UpdateCheckService
import com.aharou.feature.settings.data.remote.UpdateInfo
import com.aharou.feature.settings.data.repository.UpdateChannel
import com.aharou.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.aharou.feature.settings.data.repository.UpdatePreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateControllerTest {
    private val prefs = MutableStateFlow(UpdatePreferences(true, true, true, UpdateChannel.STABLE))
    private val settings = mockk<UpdateCheckSettingsRepository>(relaxed = true)
    private val service = mockk<UpdateCheckService>()
    private val downloader = mockk<UpdateApkDownloader>()
    private val gate = mockk<UpdateInstallGate>()
    private val silent = mockk<UpdateSilentInstaller>()
    private val release = UpdateCheckResult.NewVersion(UpdateInfo("v2.90.2", "notes", emptyList(), "app.apk", 7L))
    private val digest = "f".repeat(64)
    private lateinit var controller: AppUpdateController

    @Before fun before() {
        Dispatchers.setMain(StandardTestDispatcher())
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { settings.preferences } returns prefs
        every { settings.autoCheckEnabled } answers { prefs.value.check }
        every { settings.autoDownloadEnabled } answers { prefs.value.download }
        every { settings.autoInstallEnabled } answers { prefs.value.install }
        every { settings.channel } answers { prefs.value.channel }
        every { settings.shouldCheck(any()) } returns true
        every { settings.lastNotifiedTag } returns release.info.latestTag
        every { settings.currentVersionName() } returns "2.90.1"
        every { settings.downloadedPath } returns null
        every { settings.claimSilentInstall(digest) } returns true
        coEvery { service.checkForUpdate(any(), any()) } returns release
        coEvery { downloader.download(any(), any(), any(), any(), any(), any()) } returns File("app.apk")
        coEvery { gate.awaitIdle() } returns Unit
        coEvery { silent.prepare(any(), any(), any()) } returns UpdatePreparation.Verified(digest)
        coEvery { silent.install(any(), digest) } returns null
        controller = AppUpdateController(settings, service, downloader, gate, silent)
    }

    @After fun after() {
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    @Test fun previouslyNotifiedVersionDownloadsWithoutDialogAndInstallsOnce() = runTest {
        controller.check(false)
        controller.check(false)
        runCurrent()
        assertEquals(UpdateCheckUiState.Idle, controller.checkState.value)
        assertTrue(controller.downloadState.value is UpdateDownloadUiState.Installing)
        controller.check(false)
        runCurrent()
        coVerify(exactly = 1) { downloader.download(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { silent.install(any(), digest) }
    }

    @Test fun firstNoticeDoesNotInterruptWhenBothSwitchesAreEnabled() = runTest {
        every { settings.lastNotifiedTag } returns null
        controller.check(false)
        runCurrent()
        assertEquals(UpdateCheckUiState.Idle, controller.checkState.value)
        coVerify(exactly = 1) { silent.install(any(), digest) }
    }

    @Test fun failedDownloadIsEligibleForRetryWithoutAnotherVersionNotice() = runTest {
        coEvery { downloader.download(any(), any(), any(), any(), any(), any()) } throws java.io.IOException("offline")
        controller.check(false)
        runCurrent()
        verify { settings.markCheck(true) }
        assertTrue(controller.downloadState.value is UpdateDownloadUiState.Failed)
        coEvery { downloader.download(any(), any(), any(), any(), any(), any()) } returns File("app.apk")
        controller.check(false)
        runCurrent()
        coVerify(exactly = 1) { silent.install(any(), digest) }
    }

    @Test fun duplicateDigestAfterRestartDoesNotSubmitAnotherInstall() = runTest {
        every { settings.claimSilentInstall(digest) } returns false
        controller.check(false)
        runCurrent()
        coVerify(exactly = 0) { silent.install(any(), any()) }
        val ready = controller.downloadState.value as UpdateDownloadUiState.Ready
        assertEquals("ALREADY_ATTEMPTED", ready.installError)
        assertEquals(ready.apkPath, controller.claim(ready))
    }

    @Test fun togglesActOnAlreadyDiscoveredRelease() = runTest {
        prefs.value = prefs.value.copy(download = false, install = false)
        runCurrent()
        controller.check(true)
        runCurrent()
        coVerify(exactly = 0) { downloader.download(any(), any(), any(), any(), any(), any()) }
        prefs.value = prefs.value.copy(download = true)
        runCurrent()
        assertTrue(controller.downloadState.value is UpdateDownloadUiState.Ready)
        prefs.value = prefs.value.copy(install = true)
        runCurrent()
        coVerify(exactly = 1) { silent.install(any(), digest) }
    }

    @Test fun busyAfterVerificationWaitsAgainAndCancellingDoesNotInstall() = runTest {
        val idle = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { gate.awaitIdle() } coAnswers { if (++calls == 2) idle.await(); Unit }
        controller.check(false)
        runCurrent()
        assertEquals(2, calls)
        assertTrue((controller.downloadState.value as UpdateDownloadUiState.Ready).autoPending)
        prefs.value = prefs.value.copy(install = false)
        runCurrent()
        idle.complete(Unit)
        runCurrent()
        coVerify(exactly = 0) { silent.install(any(), any()) }
        assertEquals(false, (controller.downloadState.value as UpdateDownloadUiState.Ready).autoPending)
    }

    @Test fun idleTransitionResumesWithoutAnotherForegroundEvent() = runTest {
        val idle = CompletableDeferred<Unit>()
        coEvery { gate.awaitIdle() } coAnswers { idle.await() }
        controller.check(false)
        runCurrent()
        coVerify(exactly = 0) { silent.install(any(), any()) }
        idle.complete(Unit)
        runCurrent()
        coVerify(exactly = 1) { silent.install(any(), digest) }
    }

    @Test fun laterKeepsDownloadButDoesNotRestartApp() = runTest {
        val file = CompletableDeferred<File>()
        coEvery { downloader.download(any(), any(), any(), any(), any(), any()) } coAnswers { file.await() }
        controller.check(true)
        runCurrent()
        controller.dismiss()
        file.complete(File("app.apk"))
        runCurrent()
        assertTrue(controller.downloadState.value is UpdateDownloadUiState.Ready)
        assertEquals(UpdateCheckUiState.Idle, controller.checkState.value)
        coVerify(exactly = 0) { silent.install(any(), any()) }
    }

    @Test fun failureShowsOnlyManualFallbackAndNoSecondAutomaticCall() = runTest {
        coEvery { silent.install(any(), digest) } returns "PM_EXIT_255"
        controller.check(false)
        runCurrent()
        assertTrue(controller.checkState.value is UpdateCheckUiState.NewVersion)
        val request = controller.downloadState.value as UpdateDownloadUiState.Ready
        assertEquals("PM_EXIT_255", request.installError)
        controller.check(true)
        runCurrent()
        coVerify(exactly = 1) { silent.install(any(), digest) }
        assertEquals(request.apkPath, controller.claim(request))
    }

    @Test fun changingChannelAbandonsPendingInstallAndOldDownloadCallbacks() = runTest {
        val idle = CompletableDeferred<Unit>()
        coEvery { gate.awaitIdle() } coAnswers { idle.await() }
        coEvery { service.checkForUpdate(any(), UpdateChannel.LATEST) } returns UpdateCheckResult.UpToDate
        controller.check(false)
        runCurrent()
        prefs.value = prefs.value.copy(channel = UpdateChannel.LATEST)
        runCurrent()
        idle.complete(Unit)
        runCurrent()
        assertEquals(UpdateDownloadUiState.Idle, controller.downloadState.value)
        coVerify(exactly = 0) { silent.install(any(), any()) }
    }

    @Test fun explicitCancellationStopsTheDownload() = runTest {
        val file = CompletableDeferred<File>()
        coEvery { downloader.download(any(), any(), any(), any(), any(), any()) } coAnswers { file.await() }
        controller.check(false)
        runCurrent()
        controller.cancelDownload()
        file.complete(File("app.apk"))
        runCurrent()
        assertEquals(UpdateDownloadUiState.Idle, controller.downloadState.value)
        coVerify(exactly = 0) { silent.install(any(), any()) }
    }

    @Test fun manualCheckBypassesThrottleAndFailureUsesShortRetry() = runTest {
        every { settings.shouldCheck(any()) } returns false
        coEvery { service.checkForUpdate(any(), any()) } returns UpdateCheckResult.Error("offline")
        controller.check(false)
        runCurrent()
        coVerify(exactly = 0) { service.checkForUpdate(any(), any()) }
        controller.check(true)
        runCurrent()
        verify { settings.markCheck(true) }
        assertTrue(controller.checkState.value is UpdateCheckUiState.Error)
    }
}
