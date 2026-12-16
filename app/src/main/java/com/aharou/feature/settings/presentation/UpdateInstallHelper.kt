package com.aharou.feature.settings.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID

internal class UpdateInstallHelper(private val state: MutableStateFlow<UpdateDownloadUiState>) {
    fun prepare(path: String, tag: String, silent: Boolean): UpdateDownloadUiState.Ready? {
        val current = state.value
        if (current is UpdateDownloadUiState.Installing) return null
        val request = UpdateDownloadUiState.Ready(path, tag, UUID.randomUUID().toString())
        state.value = if (silent) UpdateDownloadUiState.Installing(request, true) else request
        return request.takeIf { silent }
    }

    fun beginSilent(request: UpdateDownloadUiState.Ready): Boolean =
        request.installError == null && state.compareAndSet(request, UpdateDownloadUiState.Installing(request, true))

    suspend fun install(
        request: UpdateDownloadUiState.Ready,
        failureCode: () -> String? = { null },
        execute: suspend () -> Boolean
    ) {
        val expected = UpdateDownloadUiState.Installing(request, true)
        if (state.value != expected) return
        val succeeded = try {
            execute()
        } catch (cancelled: CancellationException) {
            state.compareAndSet(expected, UpdateDownloadUiState.Idle)
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!succeeded) state.compareAndSet(expected, request.copy(installError = failureCode(), autoPending = false))
    }

    fun claim(request: UpdateDownloadUiState.Ready): String? =
        if (state.compareAndSet(request, UpdateDownloadUiState.Installing(request, false))) request.apkPath else null

    fun returned() {
        val installing = state.value as? UpdateDownloadUiState.Installing ?: return
        if (!installing.silent) state.compareAndSet(installing, installing.request.copy(autoPending = false))
    }

    fun failed(request: UpdateDownloadUiState.Ready) {
        state.compareAndSet(UpdateDownloadUiState.Installing(request, false), request.copy(autoPending = false))
    }
}
