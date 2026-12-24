package com.aharou.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.AgentMessageUiRow
import com.aharou.feature.agent.data.local.entity.ChatVariantMember
import kotlinx.coroutines.flow.Flow

private const val CHAT_COLUMNS = "SELECT id, sessionId, role, timestamp, toolName, isError, " +
    "isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
    "error, variantGroupId, variantIndex, substr(content, 1, 200000) AS content, " +
    "substr(toolArgs, 1, 200000) AS toolArgs, substr(reasoning, 1, 200000) AS reasoning, " +
    "substr(attachmentsJson, 1, 200000) AS attachmentsJson FROM agent_messages "

@Dao
interface AgentMessageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: AgentMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(messages: List<AgentMessageEntity>)

    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC"
    )
    fun getMessagesBySession(sessionId: String): Flow<List<AgentMessageEntity>>

    /**
     * 聊天页展示用的末段分页。
     *
     * 刻意不用 `SELECT *`：历史版本写入的消息行可能带几 MB 的正文或工具输出，整行超过
     * CursorWindow 单行上限（约 2MB）时，一进会话就抛 SQLiteBlobTooBigException。大文本列在
     * SQL 里按字符截到 20 万（UTF-8 最多 600KB）：合法行各字段落库上限为 15 万字节，永远碰不到
     * 这个阈值，只有遗留的超大行会被截断显示。signature 不截——回放要原样回传，且它不在超大列里。
     */
    @Query(
        "SELECT * FROM (" +
            "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp DESC LIMIT :limit) " +
            "ORDER BY timestamp ASC"
    )
    fun getMessagesBySessionPaged(sessionId: String, limit: Int): Flow<List<AgentMessageEntity>>

    /** 一次性读取（非 Flow），用于跨请求重建上下文历史；同用有界投影防止历史超大行撑爆 CursorWindow。 */
    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC"
    )
    suspend fun getMessagesBySessionOnce(sessionId: String): List<AgentMessageEntity>

    /** 从新到旧分页读取（插件 chat API 用）；[before]/[after] 为当前页两端的时间戳锚点。 */
    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages " +
            "WHERE sessionId = :sessionId " +
            "AND (:before IS NULL OR timestamp < :before) " +
            "AND (:after IS NULL OR timestamp > :after) " +
            "ORDER BY timestamp DESC " +
            "LIMIT :limit"
    )
    suspend fun getMessagesPageDescending(
        sessionId: String,
        before: Long?,
        after: Long?,
        limit: Int
    ): List<AgentMessageEntity>

    /**
     * 历史回放专用：只取 [com.aharou.feature.agent.domain.session.MessagePersistenceUseCase] 真正要用的列，
     * 不拉 toolArgs（单行可达 150KB），同时对大文本列做 20 万字符保护防止遗留超大行触发 CursorWindow 崩溃。
     * 字段列表必须与 [HistoryRow] 一致。
     */
    @Query(
        "SELECT id, sessionId, role, substr(content, 1, 200000) AS content, timestamp, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, toolCallId, toolName, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson, " +
            "substr(reasoning, 1, 200000) AS reasoning, signature, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, inputTokens, isCompacted, " +
            "isContextExcluded, isContextSummary, isCompactionMarker " +
            "FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC"
    )
    suspend fun getHistoryRowsBySessionOnce(sessionId: String): List<HistoryRow>

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    @Query("UPDATE agent_messages SET isCompacted = 1, compactedBySummaryId = :summaryId WHERE sessionId = :sessionId AND id IN (:headIds) AND isContextExcluded = 0")
    suspend fun markMessagesCompactedByIds(sessionId: String, headIds: List<String>, summaryId: String)

    @Query("UPDATE chat_sessions SET lastInputTokens = 0 WHERE id = :sessionId")
    suspend fun resetLastInputTokens(sessionId: String)

    @Transaction
    suspend fun commitCompaction(
        sessionId: String,
        headIds: List<String>,
        messages: List<AgentMessageEntity>,
        summaryId: String
    ) {
        headIds.chunked(900).forEach { ids ->
            markMessagesCompactedByIds(sessionId, ids, summaryId)
        }
        insertAll(messages)
        resetLastInputTokens(sessionId)
    }

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId AND (isCompactionMarker = 1 OR isContextSummary = 1)")
    suspend fun deleteCompactionMessages(sessionId: String)

    @Query("UPDATE agent_messages SET isCompacted = 0, compactedBySummaryId = NULL WHERE sessionId = :sessionId AND timestamp < :cutoff AND isCompacted = 1 AND isContextExcluded = 0 AND isContextSummary = 0 AND isCompactionMarker = 0")
    suspend fun restoreCompactedMessagesBefore(sessionId: String, cutoff: Long)

    @Transaction
    suspend fun rewindConversation(sessionId: String, cutoff: Long) {
        deleteCompactionMessages(sessionId)
        restoreCompactedMessagesBefore(sessionId, cutoff)
        deleteMessagesFromTimestamp(sessionId, cutoff)
        resetLastInputTokens(sessionId)
    }

    @Query("DELETE FROM agent_messages")
    suspend fun deleteAllMessages()

    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE id = :id LIMIT 1"
    )
    suspend fun getMessageById(id: String): AgentMessageEntity?

    /** 会话是否已有任何消息（LIMIT 1 快速判断，避免全量读取）。 */
    @Query("SELECT EXISTS(SELECT 1 FROM agent_messages WHERE sessionId = :sessionId LIMIT 1)")
    suspend fun hasMessages(sessionId: String): Boolean

    @Query("UPDATE agent_messages SET content = :content WHERE id = :id")
    suspend fun updateMessageContent(id: String, content: String)

    @Query("DELETE FROM agent_messages WHERE id = :id")
    suspend fun deleteMessageById(id: String)

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId AND timestamp >= :cutoffTimestamp")
    suspend fun deleteMessagesFromTimestamp(sessionId: String, cutoffTimestamp: Long)

    @Query("DELETE FROM agent_messages WHERE sessionId = :sessionId AND timestamp > :cutoffTimestamp")
    suspend fun deleteMessagesAfterTimestamp(sessionId: String, cutoffTimestamp: Long)

    /** 错误持久化：把本轮失败的错误文本写进指定消息行（见 [AgentMessageEntity.error]）。 */
    @Query("UPDATE agent_messages SET error = :error WHERE id = :id")
    suspend fun updateMessageError(id: String, error: String?)

    /**
     * thinking 签名失去效力（400 Invalid signature）时清掉历史上 assistant 行的签名快照。
     *
     * 只清签名与快照，[AgentMessageEntity.reasoning] 原样保留：思考文本仍要在界面上看得见，
     * 只是不能再回传给模型。返回受影响行数，为 0 说明没有可清的东西，调用方不应重试。
     */
    @Query(
        "UPDATE agent_messages SET signature = NULL, thinkingBlocksJson = NULL " +
            "WHERE sessionId = :sessionId AND role = 'assistant' AND (signature IS NOT NULL OR thinkingBlocksJson IS NOT NULL)"
    )
    suspend fun clearThinkingSignatures(sessionId: String): Int

    /**
     * 变体分组：把一组消息标记为同一 [AgentMessageEntity.variantGroupId] 的某个版本，
     * 并同步 [AgentMessageEntity.isContextExcluded]——只有当前展示的版本参与上下文回放。
     */
    @Query("UPDATE agent_messages SET variantGroupId = :groupId, variantIndex = :variantIndex, isContextExcluded = :excluded WHERE id IN (:ids)")
    suspend fun assignVariant(ids: List<String>, groupId: String, variantIndex: Int, excluded: Boolean)

    /** 只同步一批消息是否参与上下文回放（切换变体版本时用）。 */
    @Query("UPDATE agent_messages SET isContextExcluded = :excluded WHERE id IN (:ids)")
    suspend fun updateContextExcluded(ids: List<String>, excluded: Boolean)

    /**
     * 修复回退 / 重试删掉其它版本后遗留的「退出上下文」标记：变体组只剩一个版本时它必须参与回放，
     * 否则这条仅存的回答会被永久排除在模型上下文之外。
     */
    @Query(
        """
        UPDATE agent_messages SET isContextExcluded = 0
        WHERE isContextExcluded = 1 AND sessionId = :sessionId AND variantGroupId IS NOT NULL
          AND variantGroupId IN (
              SELECT variantGroupId FROM agent_messages
              WHERE sessionId = :sessionId AND variantGroupId IS NOT NULL
              GROUP BY variantGroupId HAVING COUNT(DISTINCT variantIndex) = 1
          )
        """
    )
    suspend fun repairSingletonVariantGroups(sessionId: String)

    /**
     * 把残留的「执行中」工具行（content 以占位标记开头）批量收尾为「已中断」。
     * 用于冷启动：上次进程被杀时正在执行的工具不可能仍在跑，否则其占位行会永久显示转圈。
     * 返回受影响的行数。
     */
    @Query("UPDATE agent_messages SET content = :interruptedContent, isError = 1 WHERE role = :toolRole AND content LIKE :pendingPrefix")
    suspend fun markPendingToolsInterrupted(
        toolRole: String,
        pendingPrefix: String,
        interruptedContent: String
    ): Int

    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE content LIKE '%' || :query || '%' ORDER BY timestamp ASC"
    )
    suspend fun searchMessages(query: String): List<AgentMessageEntity>

    /**
     * 跨会话搜索某工作区下的聊天记录：命中用户 / 助手正文，排除已压缩与内部摘要行。
     * [escapedQuery] 已由调用方转义 LIKE 通配符（`!` `%` `_`），配合 SQL 里的 ESCAPE '!'。
     */
    @Query(
        """
        SELECT m.id AS messageId,
               m.sessionId AS sessionId,
               s.title AS sessionTitle,
               m.role AS role,
               substr(m.content, 1, 200000) AS content,
               m.timestamp AS timestamp
        FROM agent_messages m
        JOIN chat_sessions s ON s.id = m.sessionId
        WHERE s.workspacePath = :workspacePath
          AND m.isCompacted = 0
          AND m.isContextSummary = 0
          AND m.isCompactionMarker = 0
          AND m.role IN ('USER', 'ASSISTANT')
          AND m.content LIKE '%' || :escapedQuery || '%' ESCAPE '!'
        ORDER BY m.timestamp DESC
        LIMIT :limit
        """
    )
    suspend fun searchInWorkspace(workspacePath: String, escapedQuery: String, limit: Int): List<ChatSearchMatch>

    @Query("SELECT error FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp DESC, id DESC LIMIT 1")
    fun observeLastError(sessionId: String): Flow<String?>

    @Query("SELECT id, timestamp FROM agent_messages WHERE sessionId = :sessionId ORDER BY timestamp DESC, id DESC LIMIT 1")
    suspend fun latestRowCursor(sessionId: String): ChatRowCursor?

    @Query(
        "SELECT id, timestamp, substr(content, 1, 200000) AS content, substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE sessionId = :sessionId AND role = 'USER' " +
            "AND isCompactionMarker = 0 AND isContextSummary = 0 ORDER BY timestamp DESC, id DESC LIMIT 1"
    )
    suspend fun lastUserRequest(sessionId: String): ChatUserRequest?

    @Query("SELECT id, variantIndex, timestamp FROM agent_messages WHERE sessionId = :sessionId AND variantGroupId = :groupId ORDER BY timestamp ASC, id ASC")
    suspend fun variantRows(sessionId: String, groupId: String): List<ChatVariantRow>

    @Query("SELECT id FROM agent_messages WHERE sessionId = :sessionId AND timestamp > :timestamp AND role != 'USER' ORDER BY timestamp ASC, id ASC")
    suspend fun turnIdsAfter(sessionId: String, timestamp: Long): List<String>

    @Query("SELECT id, variantIndex FROM agent_messages WHERE sessionId = :sessionId AND variantGroupId = :groupId")
    suspend fun variantMembers(sessionId: String, groupId: String): List<ChatVariantMember>

    @Query(CHAT_COLUMNS + "WHERE sessionId = :sessionId ORDER BY timestamp DESC, id DESC LIMIT :limit")
    suspend fun chatTail(sessionId: String, limit: Int): List<AgentMessageUiRow>

    @Query(
        CHAT_COLUMNS + "WHERE sessionId = :sessionId AND timestamp <= :time AND (timestamp < :time OR id < :anchor) " +
            "ORDER BY timestamp DESC, id DESC LIMIT :limit"
    )
    suspend fun chatBefore(sessionId: String, time: Long, anchor: String, limit: Int): List<AgentMessageUiRow>

    @Query(
        CHAT_COLUMNS + "WHERE sessionId = :sessionId AND timestamp >= :time " +
            "AND (timestamp > :time OR id > :anchor OR (:inclusive AND id = :anchor)) " +
            "ORDER BY timestamp ASC, id ASC LIMIT :limit"
    )
    suspend fun chatAfter(
        sessionId: String, time: Long, anchor: String, inclusive: Boolean, limit: Int,
    ): List<AgentMessageUiRow>

    @Query(
        "SELECT variantGroupId, variantIndex, MAX(timestamp) AS lastTime FROM agent_messages " +
            "WHERE sessionId = :sessionId AND variantGroupId IN (:groups) GROUP BY variantGroupId, variantIndex " +
            "ORDER BY variantIndex ASC"
    )
    suspend fun chatVariantVersions(sessionId: String, groups: List<String>): List<ChatVariantVersion>

    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages ORDER BY timestamp ASC"
    )
    suspend fun getAllOnce(): List<AgentMessageEntity>

    /** 分页读取（keyset：按 timestamp,id 字典序取 [limit] 条），供备份流式导出。 */
    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE timestamp > :lastTimestamp OR (timestamp = :lastTimestamp AND id > :lastId) " +
            "ORDER BY timestamp ASC, id ASC LIMIT :limit"
    )
    suspend fun getPageAfter(lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity>

    /** 按会话分页读取（keyset），供单会话备份流式导出。 */
    @Query(
        "SELECT id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
            "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
            "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
            "substr(content, 1, 200000) AS content, " +
            "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
            "substr(toolArgs, 1, 200000) AS toolArgs, " +
            "substr(reasoning, 1, 200000) AS reasoning, " +
            "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
            "substr(attachmentsJson, 1, 200000) AS attachmentsJson " +
            "FROM agent_messages WHERE sessionId = :sessionId AND (timestamp > :lastTimestamp OR (timestamp = :lastTimestamp AND id > :lastId)) " +
            "ORDER BY timestamp ASC, id ASC LIMIT :limit"
    )
    suspend fun getPageBySessionAfter(sessionId: String, lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity>

    /**
     * 各会话消息正文占用的字节数（降序取前 [limit] 个），供存储空间页拆解「聊天记录」构成。
     *
     * `LENGTH(CAST(x AS BLOB))` 取的是 UTF-8 字节数——直接 `LENGTH(x)` 对文本返回字符数，中文会少算三分之二。
     * 只统计几个大字段，因此是估算值：不含索引、页对齐与 WAL 开销，必然小于数据库文件本身。
     */
    @Query(
        """
        SELECT m.sessionId AS sessionId,
               s.title AS title,
               COUNT(*) AS messageCount,
               SUM(
                   LENGTH(CAST(m.content AS BLOB))
                   + LENGTH(CAST(IFNULL(m.toolCallsJson, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.toolArgs, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.reasoning, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.thinkingBlocksJson, '') AS BLOB))
                   + LENGTH(CAST(IFNULL(m.attachmentsJson, '') AS BLOB))
               ) AS bytes
        FROM agent_messages m
        LEFT JOIN chat_sessions s ON s.id = m.sessionId
        GROUP BY m.sessionId
        ORDER BY bytes DESC
        LIMIT :limit
        """
    )
    suspend fun sessionStorageUsage(limit: Int): List<SessionStorageUsage>
}

data class ChatVariantVersion(val variantGroupId: String, val variantIndex: Int, val lastTime: Long)
data class ChatVariantRow(val id: String, val variantIndex: Int, val timestamp: Long)
data class ChatRowCursor(val id: String, val timestamp: Long)
data class ChatUserRequest(val id: String, val timestamp: Long, val content: String, val attachmentsJson: String?)

/** 跨会话聊天记录搜索的命中投影（[AgentMessageDao.searchInWorkspace] 的投影）。 */
data class ChatSearchMatch(
    val messageId: String,
    val sessionId: String,
    val sessionTitle: String,
    val role: String,
    val content: String,
    val timestamp: Long
)

/** 单个会话的消息占用估算（[AgentMessageDao.sessionStorageUsage] 的投影）。 */
data class SessionStorageUsage(
    val sessionId: String,
    val title: String?,
    val messageCount: Int,
    val bytes: Long
)
