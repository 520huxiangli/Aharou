package com.aharou.feature.agent.domain.schedule

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ScheduledTaskRunDao
import com.aharou.feature.agent.data.local.entity.ScheduledTaskRunEntity
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 定时任务的逐次运行记录（`scheduled_task_runs`）的唯一写入口。
 *
 * 触发时先由调度器落一条「已触发，执行中」，跑完再按同一个 id 覆盖成真实结果——
 * 进程在运行中被杀时，历史里仍能看到这次触发发生过。
 *
 * **写入失败只记日志**：记录是观测手段，绝不能因为它失败而影响任务本身的执行与结果回写。
 * 每个任务只保留 [ScheduledTaskRunEntity.MAX_RUNS_PER_TASK] 条，插入后立即回收过期记录。
 */
@Singleton
class ScheduledTaskRunRecorder @Inject constructor(
    private val dao: ScheduledTaskRunDao,
) {

    /**
     * 写一条运行记录；[id] 传触发时生成的同一个值即为覆盖更新。
     *
     * @param firedAt 触发时刻（不是完成时刻），供历史按真实触发顺序排列。
     * @param summary 结果摘要，超出 [SUMMARY_LIMIT] 截断。
     */
    suspend fun record(
        taskId: String,
        firedAt: Long,
        ok: Boolean,
        summary: String,
        triggerType: String,
        sessionId: String? = null,
        id: String = UUID.randomUUID().toString(),
    ): String {
        val entity = ScheduledTaskRunEntity(
            id = id,
            taskId = taskId,
            sessionId = sessionId,
            firedAt = firedAt,
            ok = ok,
            summary = summary.trim().take(SUMMARY_LIMIT),
            triggerType = triggerType,
        )
        runCatching {
            dao.insert(entity)
            dao.trimToLatest(taskId)
        }.onFailure { FileLogger.w(TAG, "写入定时任务运行记录失败: $taskId", it) }
        return id
    }

    /** 只读查询：按触发时刻倒序分页。失败返回空列表，不把异常抛给界面。 */
    suspend fun list(taskId: String, limit: Int = DEFAULT_PAGE_SIZE, offset: Int = 0): List<ScheduledTaskRunEntity> =
        runCatching {
            dao.listByTask(
                taskId = taskId,
                limit = limit.coerceIn(1, MAX_PAGE_SIZE),
                offset = offset.coerceAtLeast(0),
            )
        }.getOrElse { e ->
            FileLogger.w(TAG, "读取定时任务运行记录失败: $taskId", e)
            emptyList()
        }

    companion object {
        /** 摘要截断长度：够看清这轮结论，又不至于把整篇回复塞进列表。 */
        const val SUMMARY_LIMIT = 200

        const val DEFAULT_PAGE_SIZE = 20
        const val MAX_PAGE_SIZE = ScheduledTaskRunEntity.MAX_RUNS_PER_TASK

        private const val TAG = "ScheduledTaskRunRecorder"
    }
}
