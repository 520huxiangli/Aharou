package com.aharou.feature.agent.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 定时任务的一次运行记录：每触发一次落一条。
 *
 * 与 [ScheduledTaskEntity] 的区别：那边只留「上次结果」一个字段，覆盖式更新；
 * 这张表按 [firedAt] 保留历史，任务详情页据此还原「什么时候跑过、成没成、结论是什么」。
 * 每个任务只保留最近 [MAX_RUNS_PER_TASK] 条，超出部分由 DAO 的 trim 方法清掉。
 */
@Entity(
    tableName = "scheduled_task_runs",
    indices = [Index(value = ["taskId", "firedAt"])]
)
data class ScheduledTaskRunEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    /** 这轮跑在哪个会话里；事件触发前就失败等场景可能没有会话。 */
    val sessionId: String? = null,
    /** 触发时刻（epoch 毫秒）。 */
    val firedAt: Long,
    /** 这轮是否成功派发并跑完。 */
    val ok: Boolean,
    /** 结果摘要（已截断），供列表展示。 */
    @ColumnInfo(defaultValue = "''")
    val summary: String = "",
    /** 触发来源，取值与 [ScheduledTaskEntity] 的 `TYPE_*` 一致。 */
    @ColumnInfo(defaultValue = "'time'")
    val triggerType: String = ScheduledTaskEntity.TYPE_TIME
) {
    companion object {
        /** 每个任务保留的运行记录条数上限。 */
        const val MAX_RUNS_PER_TASK = 200
    }
}
