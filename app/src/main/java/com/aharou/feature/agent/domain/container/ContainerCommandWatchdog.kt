package com.aharou.feature.agent.domain.container

import com.aharou.core.util.FileLogger
import com.aharou.core.util.ProcessIdentity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 容器命令看门狗与进程树清理辅助。
 *
 * 从 [LinuxContainerEngine] 拆出以控制主引擎文件不触及架构门禁的单文件行数上限，
 * 并集中维护「总超时 + 流式无进展超时 + 凭据弹窗宽限」三条终止语义。
 */
internal object ContainerCommandWatchdog {

    private const val TAG = "LinuxContainerEngine"

    fun launch(
        scope: CoroutineScope,
        process: Process,
        identity: ProcessIdentity.Handle?,
        timeoutMs: Long,
        timedOut: AtomicBoolean,
        command: String,
        credentialPromptInFlight: AtomicInteger,
        runtimeProcessStore: RuntimeProcessStore,
        idleTimeoutMs: Long? = null,
        lastProgressAt: AtomicLong? = null,
    ): Job = scope.launch {
        val startedAt = System.currentTimeMillis()
        if (idleTimeoutMs != null && lastProgressAt != null) {
            while (true) {
                val now = System.currentTimeMillis()
                val elapsed = now - startedAt
                val idle = now - lastProgressAt.get()
                val remainingTotal = timeoutMs - elapsed
                val remainingIdle = idleTimeoutMs - idle
                if (remainingTotal <= 0L || remainingIdle <= 0L) {
                    if (!process.isAlive) return@launch
                    val inflight = credentialPromptInFlight.get()
                    if (inflight > 0 && elapsed < CommandEngine.MAX_TIMEOUT_MS) {
                        FileLogger.i(TAG, "凭据弹窗在途(${inflight})，watchdog 暂缓，再等 60000ms: ${sanitizeCommandForLog(command)}")
                        delay(minOf(60_000L, CommandEngine.MAX_TIMEOUT_MS - elapsed))
                        continue
                    }
                    timedOut.set(true)
                    FileLogger.w(
                        TAG,
                        "流式命令超时终止（total=${elapsed}ms/${timeoutMs}ms, idle=${idle}ms/${idleTimeoutMs}ms）: ${sanitizeCommandForLog(command)}"
                    )
                    terminateTree(process, identity, command, runtimeProcessStore)
                    return@launch
                }
                delay(minOf(remainingTotal, remainingIdle, 5_000L).coerceAtLeast(500L))
                if (!process.isAlive) return@launch
            }
        }
        var remaining = timeoutMs
        var totalWaited = 0L
        while (true) {
            delay(remaining)
            if (!process.isAlive) return@launch
            totalWaited += remaining
            val inflight = credentialPromptInFlight.get()
            if (inflight > 0 && totalWaited < CommandEngine.MAX_TIMEOUT_MS) {
                // 凭据弹窗在途：宽限 1min（不超过绝对上限），再回查。
                FileLogger.i(TAG, "凭据弹窗在途(${inflight})，watchdog 暂缓，再等 60000ms: ${sanitizeCommandForLog(command)}")
                remaining = minOf(60_000L, CommandEngine.MAX_TIMEOUT_MS - totalWaited)
                continue
            }
            timedOut.set(true)
            FileLogger.w(TAG, "命令执行超过 ${timeoutMs}ms（累计等待 ${totalWaited}ms，inflight=${inflight}），终止进程: ${sanitizeCommandForLog(command)}")
            terminateTree(process, identity, command, runtimeProcessStore)
            return@launch
        }
    }

    /**
     * 终止命令进程树。PRoot 会忽略 SIGTERM，必须靠 [ProcessIdentity] 代次核验收敛整棵树。
     */
    fun terminateTree(
        process: Process,
        identity: ProcessIdentity.Handle?,
        command: String,
        runtimeProcessStore: RuntimeProcessStore,
    ) {
        FileLogger.i(
            TAG,
            "终止命令进程树 alive=${process.isAlive} pid=${identity?.pid} 命令=${sanitizeCommandForLog(command)}"
        )
        if (identity == null) {
            FileLogger.w(TAG, "拿不到命令进程 pid，退化为直接 destroy: ${sanitizeCommandForLog(command)}")
            if (process.isAlive) {
                runCatching { process.destroy() }
                runCatching { process.destroyForcibly() }
            }
            return
        }
        if (ProcessIdentity.terminateTree(identity)) {
            runtimeProcessStore.clear(identity.pid)
        } else {
            FileLogger.w(TAG, "进程树未确认终止（身份不可用或未观察到退出）: ${sanitizeCommandForLog(command)}")
        }
    }
}
