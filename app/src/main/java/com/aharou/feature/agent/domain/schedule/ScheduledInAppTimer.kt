package com.aharou.feature.agent.domain.schedule

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.domain.schedule.trigger.TriggerType
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 进程内的准点触发。
 *
 * 精确闹钟在 Android 12+ 没拿到「闹钟和提醒」权限时会退化成不精确闹钟，到点可能晚几分钟；
 * 进程活着、界面在前台时，用户眼前就是那个倒计时，迟到会非常明显。这个计时器只在
 * **进程可执行（App 处于前台）** 时等待最近一个到点时刻并调用 [ScheduledTaskDispatcher]，
 * 让任务准点跑；App 不在前台时一律不管，交给闹钟与 15 分钟兜底 Worker。
 *
 * **不会重复执行**：触发走的还是 [ScheduledTaskDispatcher.dispatchDue]，认领是 DAO 里的
 * compare-and-set（`claim`）；闹钟、Worker、本计时器谁先认领谁跑，其余路径拿到 0 行即放弃。
 *
 * **不是新的唤醒源**：只用协程 `delay` 等墙钟，不申请 Alarm、不持 WakeLock、不要求后台运行。
 */
@Singleton
class ScheduledInAppTimer @Inject constructor(
    private val dao: ScheduledTaskDao,
    private val dispatcher: ScheduledTaskDispatcher,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()

    @Volatile
    private var job: Job? = null

    /** 跟随 App 启动；重复调用无副作用。 */
    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch {
                runCatching { plan() }
                    .onFailure { FileLogger.w(TAG, "前台准点计时器退出", it) }
            }
        }
    }

    /** 跟随 App 停止（当前由 Application 持有到进程结束，保留给测试与未来显式停用）。 */
    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    private suspend fun plan() {
        // 任务表任何改动（新建、编辑、认领推进 nextRunAt）都重新排一次，避免按旧时刻干等。
        combine(
            dao.observeAll(),
            ProcessLifecycleOwner.get().lifecycle.currentStateFlow,
        ) { tasks, state -> tasks to state }
            .collectLatest { (_, state) ->
                // 退到后台就不再抢：此刻起前台服务可能被系统拦，闹钟那条路更可靠。
                if (!state.isAtLeast(Lifecycle.State.STARTED)) return@collectLatest
                waitAndFire()
            }
    }

    private suspend fun waitAndFire() = coroutineScope {
        while (currentCoroutineContext().isActive && canFire()) {
            val now = System.currentTimeMillis()
            val next = nextDueAt()
            when {
                // 没有时间类任务：任务表一改会经上面那条流重新唤醒，这里只是兜底复查。
                next == null -> delay(IDLE_RECHECK_MS)
                next > now -> sleepUntil(next)
                else -> {
                    // 认领失败（全局暂停、被闹钟抢走但 nextRunAt 尚未刷新）时不要空转。
                    delay(if (fire() > 0) RETRY_AFTER_ATTEMPT_MS else REFUSED_BACKOFF_MS)
                }
            }
        }
    }

    /**
     * 认领之后必须一路派发到拉起执行服务：认领会改 `nextRunAt` 触发上面的任务流重新发射，
     * collectLatest 随即取消本轮等待；若让派发跟着被取消，就会出现「已认领但没跑」的丢任务。
     */
    private suspend fun fire(): Int = withContext(NonCancellable) {
        runCatching { dispatcher.dispatchDue() }
            .onFailure { FileLogger.w(TAG, "前台准点触发失败", it) }
            .getOrDefault(0)
    }

    /** 最近的到点时刻；只认时间类触发，事件类任务的 nextRunAt 是事件标记不是计划。 */
    private suspend fun nextDueAt(): Long? =
        dao.getAllOnce()
            .asSequence()
            .filter { it.enabled && (it.maxRuns == 0 || it.runCount < it.maxRuns) }
            .filter { TriggerType.isTimeTrigger(it) }
            // 单次任务跑完后 nextRunAt 会被推进到 Long.MAX_VALUE 作为「没有下一次」的哨兵，
            // 这种任务不该让计时器按远未来时刻分段空转。
            .filter { it.nextRunAt != Long.MAX_VALUE }
            .minOfOrNull { it.nextRunAt }

    /** 分段睡，最多睡 [SLEEP_STEP_MS]：设备休眠会让一次长 delay 偏晚，到点前再校一次墙钟。 */
    private suspend fun sleepUntil(at: Long) {
        while (true) {
            val remaining = at - System.currentTimeMillis()
            if (remaining <= 0L) return
            delay(remaining.coerceAtMost(SLEEP_STEP_MS))
        }
    }

    /** 只在 App 处于前台（至少一个 Activity STARTED）时可执行。 */
    private fun canFire(): Boolean = runCatching {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(false)

    private companion object {
        const val TAG = "ScheduledInAppTimer"

        /** 等待期间的墙钟复查步长，与 iOS 侧 30 秒一步的做法一致。 */
        const val SLEEP_STEP_MS = 30_000L

        /** 没有到点任务时的兜底复查间隔；正常由任务表变更即时唤醒。 */
        const val IDLE_RECHECK_MS = 5 * 60_000L

        /** 一次触发尝试后至少隔这么久再看，避免认领失败时空转。 */
        const val RETRY_AFTER_ATTEMPT_MS = 15_000L

        /** 自己都没派出任何任务（全局暂停等）：放慢重试，不在前台空转。 */
        const val REFUSED_BACKOFF_MS = 60_000L
    }
}
