package com.aharou.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aharou.feature.agent.data.local.entity.ScheduledTaskRunEntity

@Dao
interface ScheduledTaskRunDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(run: ScheduledTaskRunEntity)

    /** 按触发时刻倒序分页：越靠前越新，同一时刻用 id 兜底保证顺序稳定。 */
    @Query(
        "SELECT * FROM scheduled_task_runs WHERE taskId = :taskId " +
            "ORDER BY firedAt DESC, id DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun listByTask(taskId: String, limit: Int, offset: Int): List<ScheduledTaskRunEntity>

    /** 只保留该任务最近 [keep] 条，返回清掉的条数。 */
    @Query(
        "DELETE FROM scheduled_task_runs WHERE taskId = :taskId AND id NOT IN (" +
            "SELECT id FROM scheduled_task_runs WHERE taskId = :taskId " +
            "ORDER BY firedAt DESC, id DESC LIMIT :keep)"
    )
    suspend fun deleteOlderRuns(taskId: String, keep: Int): Int

    /** 保留窗口固定为 [ScheduledTaskRunEntity.MAX_RUNS_PER_TASK]。 */
    suspend fun trimToLatest(taskId: String): Int =
        deleteOlderRuns(taskId, ScheduledTaskRunEntity.MAX_RUNS_PER_TASK)

    @Query("DELETE FROM scheduled_task_runs WHERE taskId = :taskId")
    suspend fun deleteByTask(taskId: String): Int
}
