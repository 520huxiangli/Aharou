package com.aharou.feature.remotedevice.domain

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

internal class RemoteAiTurns(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val running = ConcurrentHashMap<String, Job>()

    suspend fun run(device: String, timeoutMs: Long, block: suspend () -> String): String? {
        // 调用方持有设备长任务锁，但上次等待超时后锁已释放，实际执行可能仍在落库。
        running[device]?.join()
        val turn = scope.async(start = CoroutineStart.LAZY) { block() }
        running[device] = turn
        turn.invokeOnCompletion { running.remove(device, turn) }
        turn.start()
        return try {
            withTimeoutOrNull(timeoutMs) { turn.await() }
        } catch (cancelled: CancellationException) {
            turn.cancel(cancelled)
            throw cancelled
        }
    }
}
