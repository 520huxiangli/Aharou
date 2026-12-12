package com.aharou.feature.agent.domain.schedule

import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.data.local.entity.ScheduledTaskEntity
import com.aharou.feature.agent.domain.schedule.trigger.GeofenceTriggerManager
import com.aharou.feature.agent.domain.schedule.trigger.McpResourceSubscriptionManager
import com.aharou.feature.agent.domain.schedule.trigger.TriggerType
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow

/**
 * 定时任务的读写入口（设置页与调度层共用）。
 *
 * 周期不得低于 WorkManager 的下限；停用期间错过的执行不补跑，每日任务仍按指定时刻调度。
 */
@Singleton
class ScheduledTaskRepository @Inject constructor(
    private val dao: ScheduledTaskDao,
    private val geofence: GeofenceTriggerManager,
    private val mcpResources: McpResourceSubscriptionManager,
) {

    fun observeAll(): Flow<List<ScheduledTaskEntity>> = dao.observeAll()

    /** 一次性读取（配置通道等非流式消费方用）。 */
    suspend fun all(): List<ScheduledTaskEntity> = dao.getAllOnce()

    suspend fun get(id: String): ScheduledTaskEntity? = dao.getById(id)

    suspend fun upsert(task: ScheduledTaskEntity) {
        dao.upsertPreservingPending(task)
        // 配置通道改字段走的是 upsert，不经过 save；围栏与 MCP 订阅也得跟着对齐。
        runCatching { geofence.syncAll() }
        runCatching { mcpResources.syncAll() }
    }

    suspend fun delete(id: String) {
        dao.deleteById(id)
        // 任务没了，它对应的系统围栏也得撤掉，否则会一直占着一个位置监听。
        runCatching { geofence.syncAll() }
        runCatching { mcpResources.syncAll() }
    }

    /**
     * 新建或更新一个任务。周期收敛到下限；新建时下次运行由调度类型决定。
     * 更新时：只改了名称/指令等不影响调度的字段就保留原计划，改了调度方式才重排。
     *
     * 事件类触发（见 [TriggerType.isTimeTrigger]）没有「到点」可言：它的 nextRunAt 只是
     * 「事件已投递进来」的标记，静息时统一停放到 [PARKED_NEXT_RUN_AT]，绝不按时间算——
     * 否则一到点就会被当成时间触发自己跑掉。
     */
    suspend fun save(
        existing: ScheduledTaskEntity?,
        name: String,
        prompt: String,
        targetSessionId: String?,
        workspacePath: String?,
        intervalMinutes: Int,
        maxRuns: Int,
        enabled: Boolean,
        scheduleType: String = ScheduledTaskEntity.TYPE_INTERVAL,
        dailyMinuteOfDay: Int = 9 * 60,
        onceAtMillis: Long = 0L,
        triggerType: String = ScheduledTaskEntity.TYPE_TIME,
        triggerPackage: String = "",
        triggerBatteryBelow: Int = -1,
        triggerOnCharging: Boolean = false,
        triggerSsid: String = "",
        triggerLatitude: Double? = null,
        triggerLongitude: Double? = null,
        triggerRadiusMeters: Int = 200,
        triggerOnEnter: Boolean = true,
        triggerOnExit: Boolean = true,
        triggerMcpServer: String = "",
        triggerMcpResourceUri: String = "",
        conditionWindowFrom: Int = -1,
        conditionWindowTo: Int = -1,
        condRequireCharging: Boolean = false,
        condMinBattery: Int = -1,
        debounceMinutes: Int = 10,
        now: Long = System.currentTimeMillis()
    ): ScheduledTaskEntity {
        val interval = ScheduledTaskScheduler.normalizeInterval(intervalMinutes)
        // 两端都填 00:00 的窗口没有实用价值（任务时刻本身就是 00:00 的话不需要窗口），落库前抹成「不限」，
        // 否则它会变成一道每天只开一分钟的隐形闸门（2026-10-29 群友踩过）。
        val unlimitedWindow = conditionWindowFrom == 0 && conditionWindowTo == 0
        val timeTriggered = TriggerType.isTimeTrigger(triggerType)
        val scheduleChanged = existing == null ||
            existing.triggerType != triggerType ||
            existing.scheduleType != scheduleType ||
            existing.intervalMinutes != interval ||
            existing.dailyMinuteOfDay != dailyMinuteOfDay ||
            existing.onceAtMillis != onceAtMillis
        val task = ScheduledTaskEntity(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name,
            prompt = prompt,
            targetSessionId = targetSessionId,
            workspacePath = workspacePath,
            intervalMinutes = interval,
            scheduleType = scheduleType,
            dailyMinuteOfDay = dailyMinuteOfDay.coerceIn(0, 24 * 60 - 1),
            onceAtMillis = if (scheduleType == ScheduledTaskEntity.TYPE_ONCE) onceAtMillis else 0L,
            triggerType = triggerType,
            triggerPackage = triggerPackage,
            triggerBatteryBelow = triggerBatteryBelow.coerceIn(-1, 100),
            triggerOnCharging = triggerOnCharging,
            triggerSsid = triggerSsid,
            triggerLatitude = triggerLatitude,
            triggerLongitude = triggerLongitude,
            triggerRadiusMeters = triggerRadiusMeters.coerceIn(
                GeofenceTriggerManager.MIN_RADIUS_METERS,
                GeofenceTriggerManager.MAX_RADIUS_METERS,
            ),
            triggerOnEnter = triggerOnEnter,
            triggerOnExit = triggerOnExit,
            triggerMcpServer = triggerMcpServer.trim(),
            triggerMcpResourceUri = triggerMcpResourceUri.trim(),
            conditionWindowFrom = if (unlimitedWindow) -1 else windowBound(conditionWindowFrom),
            conditionWindowTo = if (unlimitedWindow) -1 else windowBound(conditionWindowTo),
            condRequireCharging = condRequireCharging,
            condMinBattery = condMinBattery.takeIf { it > 0 }?.coerceIn(1, 100) ?: -1,
            debounceMinutes = debounceMinutes.coerceAtLeast(0),
            runMode = existing?.runMode ?: ScheduledTaskEntity.RUN_SINGLE,
            enabled = enabled,
            nextRunAt = when {
                // 事件类：只有「这次投递还没被认领」时才保留原值，改个名字不该把刚发生的事件吃掉。
                !timeTriggered -> existing
                    ?.takeIf { !TriggerType.isTimeTrigger(it) && it.nextRunAt <= now }
                    ?.nextRunAt
                    ?: PARKED_NEXT_RUN_AT
                scheduleChanged -> when (scheduleType) {
                    ScheduledTaskEntity.TYPE_DAILY ->
                        ScheduledTaskScheduler.nextDailyOccurrence(dailyMinuteOfDay, now)
                    ScheduledTaskEntity.TYPE_ONCE -> onceAtMillis
                    else -> ScheduledTaskScheduler.nextRunAfter(now, interval)
                }
                else -> existing.nextRunAt
            },
            lastRunAt = existing?.lastRunAt,
            lastOutcome = existing?.lastOutcome,
            runCount = existing?.runCount ?: 0,
            maxRuns = maxRuns,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
            // 编辑任务不打断已经派发、还没跑的指令：挂起的照旧捡起。
            pendingRunPrompt = if (enabled) existing?.pendingRunPrompt else null,
        )
        dao.upsertPreservingPending(task)
        // 位置触发不靠调度器，而是系统围栏回调：任务存下来之后得把围栏对齐一次。
        // 非位置类任务也会走到这里，syncAll 内部按类型过滤，开销只是查一次库。
        runCatching { geofence.syncAll() }
        runCatching { mcpResources.syncAll() }
        return task
    }

    /**
     * 启用/停用；重新启用时把时间推到下一个周期，避免立刻补跑一次。
     * 事件类任务没有周期可推：静息值与尚未被认领的那次事件投递都原样保留，只翻启用开关。
     */
    suspend fun setEnabled(id: String, enabled: Boolean, now: Long = System.currentTimeMillis()) {
        val task = dao.getById(id) ?: return
        if (enabled && TriggerType.isTimeTrigger(task) && task.nextRunAt <= now) {
            dao.upsertPreservingPending(
                task.copy(
                    enabled = true,
                    nextRunAt = if (task.scheduleType == ScheduledTaskEntity.TYPE_DAILY) {
                        ScheduledTaskScheduler.nextDailyOccurrence(task.dailyMinuteOfDay, now)
                    } else {
                        ScheduledTaskScheduler.nextRunAfter(now, task.intervalMinutes)
                    },
                    updatedAt = now
                ),
                preserveNextRunAt = false,
            )
        } else {
            dao.setEnabled(id, enabled, now)
        }
        runCatching { geofence.syncAll() }
        runCatching { mcpResources.syncAll() }
    }

    /** 时段边界：-1 表示不限，其余收敛到当天分钟数范围。 */
    private fun windowBound(minuteOfDay: Int): Int =
        if (minuteOfDay < 0) -1 else minuteOfDay.coerceIn(0, 24 * 60 - 1)

    private companion object {
        /** 事件类任务静息时的 nextRunAt：远期值，等下一次事件再来改写。 */
        const val PARKED_NEXT_RUN_AT = Long.MAX_VALUE
    }
}
