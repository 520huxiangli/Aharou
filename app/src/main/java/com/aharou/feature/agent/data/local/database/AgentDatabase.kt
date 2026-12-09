package com.aharou.feature.agent.data.local.database

import androidx.room.Database
import androidx.room.RoomDatabase
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.AgentTaskDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.CheckpointDao
import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.agent.data.local.dao.ScheduledTaskDao
import com.aharou.feature.agent.data.local.dao.ScheduledTaskRunDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.data.local.dao.ToolCallReceiptDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.AgentTaskEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.CheckpointEntity
import com.aharou.feature.agent.data.local.entity.CheckpointFileSnapshotEntity
import com.aharou.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aharou.feature.agent.data.local.entity.ScheduledTaskEntity
import com.aharou.feature.agent.data.local.entity.ScheduledTaskRunEntity
import com.aharou.feature.agent.data.local.entity.TodoItemEntity
import com.aharou.feature.agent.data.local.entity.ToolCallReceiptEntity
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestionDao
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestionEntity
import com.aharou.feature.agent.domain.workflow.ContextOperationDao
import com.aharou.feature.agent.domain.workflow.ContextOperationEntity
import com.aharou.feature.backup.data.local.dao.BackupTargetDao
import com.aharou.feature.backup.data.local.entity.BackupTargetEntity
import com.aharou.feature.settings.data.local.dao.AIProviderDao
import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import com.aharou.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aharou.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aharou.feature.workspace.data.local.entity.RemoteMountEntity

@Database(
    entities = [AgentMessageEntity::class, ChatSessionEntity::class, AgentTaskEntity::class, ScheduledTaskEntity::class, ScheduledTaskRunEntity::class, AIProviderEntity::class, RemoteConnectionEntity::class, RemoteMountEntity::class, TodoItemEntity::class, CheckpointEntity::class, CheckpointFileSnapshotEntity::class, LlmCallRecordEntity::class, BackupTargetEntity::class, PendingUserQuestionEntity::class, ToolCallReceiptEntity::class, ContextOperationEntity::class],
    version = AgentDatabase.SCHEMA_VERSION,
    exportSchema = true
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun agentMessageDao(): AgentMessageDao
    abstract fun agentTaskDao(): AgentTaskDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun scheduledTaskRunDao(): ScheduledTaskRunDao
    abstract fun chatSessionDao(): ChatSessionDao
    abstract fun aiProviderDao(): AIProviderDao
    abstract fun remoteConnectionDao(): RemoteConnectionDao
    abstract fun todoItemDao(): TodoItemDao
    abstract fun checkpointDao(): CheckpointDao
    abstract fun llmCallRecordDao(): LlmCallRecordDao
    abstract fun backupTargetDao(): BackupTargetDao
    abstract fun pendingUserQuestionDao(): PendingUserQuestionDao
    abstract fun toolCallReceiptDao(): ToolCallReceiptDao
    abstract fun contextOperationDao(): ContextOperationDao

    companion object {
        const val SCHEMA_VERSION = 90

        /** 数据库文件名（落在 `databases/` 下，另有 Room 默认 WAL 模式产生的 `-wal`/`-shm`）。 */
        const val DATABASE_NAME = "aicode_agent_db"
    }
}
