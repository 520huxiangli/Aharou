package com.aharou.feature.agent.domain.session

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.AgentTaskDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.data.local.dao.ToolCallReceiptDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.checkpoint.CheckpointManager
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.presentation.MessageRole
import dagger.Lazy
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

@Singleton
class SessionUseCase private constructor(
    private val chatSessionDao: ChatSessionDao,
    private val agentMessageDao: AgentMessageDao,
    private val messageArchiveStore: MessageArchiveStore,
    private val todoItemDao: TodoItemDao?,
    private val agentTaskDao: AgentTaskDao?,
    private val toolCallReceiptDao: ToolCallReceiptDao?,
    private val checkpointManagerProvider: (() -> CheckpointManager)?,
    private val toolRegistry: Lazy<ToolRegistry>? = null
) {
    /**
     * Hilt 注入入口：用 [Lazy] 延迟取 [CheckpointManager]，切断
     * `WorkspaceRepository -> SessionUseCase -> CheckpointManager -> FileAccessProvider -> WorkspaceRepository` 依赖环。
     */
    @Inject
    constructor(
        chatSessionDao: ChatSessionDao,
        agentMessageDao: AgentMessageDao,
        messageArchiveStore: MessageArchiveStore,
        todoItemDao: TodoItemDao,
        agentTaskDao: AgentTaskDao,
        toolCallReceiptDao: ToolCallReceiptDao,
        checkpointManager: Lazy<CheckpointManager>,
        toolRegistry: Lazy<ToolRegistry>
    ) : this(
        chatSessionDao = chatSessionDao,
        agentMessageDao = agentMessageDao,
        messageArchiveStore = messageArchiveStore,
        todoItemDao = todoItemDao,
        agentTaskDao = agentTaskDao,
        toolCallReceiptDao = toolCallReceiptDao,
        checkpointManagerProvider = { checkpointManager.get() },
        toolRegistry = toolRegistry
    )

    /** 兼容既有三参单测构造。 */
    constructor(
        chatSessionDao: ChatSessionDao,
        agentMessageDao: AgentMessageDao,
        messageArchiveStore: MessageArchiveStore
    ) : this(
        chatSessionDao = chatSessionDao,
        agentMessageDao = agentMessageDao,
        messageArchiveStore = messageArchiveStore,
        todoItemDao = null,
        agentTaskDao = null,
        toolCallReceiptDao = null,
        checkpointManagerProvider = null
    )

    /** 兼容单测直接传入 [CheckpointManager] 实例。 */
    constructor(
        chatSessionDao: ChatSessionDao,
        agentMessageDao: AgentMessageDao,
        messageArchiveStore: MessageArchiveStore,
        todoItemDao: TodoItemDao?,
        agentTaskDao: AgentTaskDao?,
        toolCallReceiptDao: ToolCallReceiptDao?,
        checkpointManager: CheckpointManager?
    ) : this(
        chatSessionDao = chatSessionDao,
        agentMessageDao = agentMessageDao,
        messageArchiveStore = messageArchiveStore,
        todoItemDao = todoItemDao,
        agentTaskDao = agentTaskDao,
        toolCallReceiptDao = toolCallReceiptDao,
        checkpointManagerProvider = checkpointManager?.let { { it } }
    )

    companion object {
        private const val TAG = "SessionUseCase"
        const val TITLE_MAX = 20
        /** 工具占位行前缀：标记「执行中、结果未回」的孤儿，UI 与回放据此识别。 */
        const val PENDING_TOOL_MARKER = "[running]"
        /** 历史版本 emoji 前缀；冷启动收尾与回放仍需识别。 */
        const val LEGACY_PENDING_TOOL_MARKER = "\u23F3"
        /** 历史版本停止 emoji 前缀；UI 剥离结果文本时兼容。 */
        const val LEGACY_STOPPED_TOOL_MARKER = "\u23F9"
        const val INTERRUPTED_TOOL_TEXT = "执行被中断（应用已关闭）"

        /** SQLite 单条语句绑定变量上限为 999，批量删除按 400 分片留足双条件余量。 */
        private const val SQL_ID_CHUNK = 400
        private const val REVOKED_COMPACTION_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
        private const val ORPHAN_CHECKPOINT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000
    }

    /**
     * 新建会话信号：`upsertSession` 确认是首次落库后发一次，插件侧据此派发 `chat.session.created`。
     *
     * 每轮新建也都会触发「会话切换」，但与 selected 不同：这里同一 sessionId 只发一次。
     * 会话被删除时同步移出 [createdSessionIds]，IM 这类固定 id 的会话删后重建才能重新触发。
     */
    private val _createdSessions = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val createdSessions: SharedFlow<String> = _createdSessions.asSharedFlow()

    /** 已经发过 created 的会话 id；upsert 可能来自 IO 线程，用并发集合。 */
    private val createdSessionIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** 冷启动收尾：上次进程被杀时若有工具正在执行，其占位行会永久显示「执行中」；同时定期回收已撤销压缩大快照与孤儿检查点。 */
    suspend fun initColdStartCleanup() {
        runCatching {
            val n = listOf(PENDING_TOOL_MARKER, LEGACY_PENDING_TOOL_MARKER).sumOf { marker ->
                agentMessageDao.markPendingToolsInterrupted(
                    toolRole = MessageRole.TOOL.name,
                    pendingPrefix = "$marker%",
                    interruptedContent = INTERRUPTED_TOOL_TEXT
                )
            }
            if (n > 0) FileLogger.i(TAG, "冷启动收尾 $n 条残留「执行中」工具行为已中断")
        }.onFailure { FileLogger.e(TAG, "回收残留执行中工具行失败", it) }

        val now = System.currentTimeMillis()
        runCatching {
            val clearedSnapshots = chatSessionDao.clearRevokedContextOperationSnapshots()
            val deletedOps = chatSessionDao.deleteExpiredOrOrphanContextOperations(now - REVOKED_COMPACTION_RETENTION_MS)
            val deletedQuestions = chatSessionDao.deleteOrphanPendingQuestions()
            if (clearedSnapshots > 0 || deletedOps > 0 || deletedQuestions > 0) {
                FileLogger.i(TAG, "冷启动清理压缩快照=$clearedSnapshots 过期/孤儿压缩=$deletedOps 孤儿待答问题=$deletedQuestions")
            }
        }.onFailure { FileLogger.w(TAG, "冷启动清理压缩与待答孤儿记录失败", it) }

        runCatching {
            val cleaned = checkpointManagerProvider?.invoke()?.cleanupOrphanCheckpoints(now - ORPHAN_CHECKPOINT_RETENTION_MS) { sid ->
                chatSessionDao.getById(sid) != null
            } ?: 0
            if (cleaned > 0) FileLogger.i(TAG, "冷启动清理 $cleaned 个孤儿会话检查点")
        }.onFailure { FileLogger.w(TAG, "冷启动清理孤儿检查点失败", it) }
    }

    fun newSessionEntity(
        workspacePath: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String = ReasoningEffort.DEFAULT.name,
        // Aharou: 新会话默认 AUTO（自动化、免逐项确认）；用户仍可在会话内手动切 BUILD/PLAN。
        mode: String = AgentMode.AUTO.name
    ): ChatSessionEntity {
        val now = System.currentTimeMillis()
        return ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = "新会话",
            workspacePath = workspacePath,
            createdAt = now,
            updatedAt = now,
            providerId = providerId,
            model = model,
            reasoningEffort = reasoningEffort,
            mode = mode
        )
    }

    fun deriveTitle(request: String): String {
        val clean = request.trim().replace(Regex("\\s+"), " ")
        return if (clean.length <= TITLE_MAX) clean.ifBlank { "新对话" }
        else clean.take(TITLE_MAX) + "…"
    }

    /** 删除会话及其全部后代子代理会话（消息、子表记录、归档与磁盘检查点一并删除）。返回被删除的会话 id 列表。 */
    suspend fun deleteSession(id: String): List<String> {
        val targetIds = collectSessionTreeIds(listOf(id))
        purgeSessionResources(targetIds)
        targetIds.chunked(SQL_ID_CHUNK).forEach { chunk ->
            if (chunk.size == 1) chatSessionDao.delete(chunk[0]) else chatSessionDao.deleteByIds(chunk)
        }
        forgetSessions(targetIds)
        return targetIds
    }

    /** 删除某工作区下的全部会话（含任意层后代子代理会话）及全部关联资源，返回删除的会话数。 */
    suspend fun deleteSessionsByWorkspace(workspacePath: String): Int {
        val sessions = chatSessionDao.getAllSessionsByWorkspaceOnce(workspacePath)
        if (sessions.isEmpty()) return 0
        val allSessionIds = collectSessionTreeIds(sessions.map { it.id })
        val workspaceIdSet = sessions.mapTo(HashSet()) { it.id }
        val extraDescendantIds = allSessionIds.filter { it !in workspaceIdSet }
        purgeSessionResources(allSessionIds)
        chatSessionDao.deleteByWorkspace(workspacePath)
        extraDescendantIds.chunked(SQL_ID_CHUNK).forEach { chunk ->
            chatSessionDao.deleteByIds(chunk)
        }
        forgetSessions(allSessionIds)
        return allSessionIds.size
    }

    private fun forgetSessions(ids: List<String>) {
        val removed = ids.toSet()
        createdSessionIds.removeAll(removed)
        toolRegistry?.get()?.releaseSessions(removed)
    }

    /** BFS 收集根与全部多层后代子会话 ID，通过 visited 集合防止异常脏数据成环。 */
    private suspend fun collectSessionTreeIds(seedIds: List<String>): List<String> {
        val visited = LinkedHashSet<String>(seedIds.size * 2)
        val queue = ArrayDeque<String>()
        for (seed in seedIds) {
            if (seed.isNotBlank() && visited.add(seed)) {
                queue.addLast(seed)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (child in chatSessionDao.getSubSessionsByParentOnce(current)) {
                if (visited.add(child.id)) {
                    queue.addLast(child.id)
                }
            }
        }
        return visited.toList()
    }

    /** 统一清理给定会话集合关联的全部消息、5 张子表、外部归档目录与 Checkpoint 磁盘快照。 */
    private suspend fun purgeSessionResources(sessionIds: List<String>) {
        if (sessionIds.isEmpty()) return
        sessionIds.forEach { sid ->
            agentMessageDao.deleteBySession(sid)
        }
        sessionIds.chunked(SQL_ID_CHUNK).forEach { chunk ->
            todoItemDao?.deleteBySessions(chunk)
            agentTaskDao?.deleteBySessions(chunk)
            toolCallReceiptDao?.deleteBySessions(chunk)
            chatSessionDao.deleteContextOperationsBySessions(chunk)
            chatSessionDao.deletePendingQuestionsBySessions(chunk)
        }
        sessionIds.forEach { sid ->
            messageArchiveStore.deleteSession(sid)
            checkpointManagerProvider?.invoke()?.clearSessionCheckpoints(sid)
        }
    }

    /** 工作区改名后，把该工作区下全部会话（含子代理会话）的 workspacePath 迁到新路径，返回迁移条数。 */
    suspend fun updateSessionsWorkspacePath(oldPath: String, newPath: String): Int =
        chatSessionDao.updateWorkspacePath(oldPath, newPath)

    suspend fun getFirstSessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        return chatSessionDao.getRootSessionsByWorkspaceOnce(workspacePath).firstOrNull()
    }

    /**
     * 工作区里一条「还没发过消息」的根会话，供新建会话时复用，避免每点一次「新建」就多插一条空会话。
     */
    suspend fun getEmptySessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        // 单次子查询完成，不再把全部根会话拉回内存逐条查。
        return chatSessionDao.getEmptyRootSessionByWorkspace(workspacePath)
    }

    /** 工作区里最近更新的根会话（忽略置顶），供启动时进入最近会话。 */
    suspend fun getMostRecentSessionOfWorkspace(workspacePath: String): ChatSessionEntity? {
        return chatSessionDao.getLatestRootSessionByWorkspace(workspacePath)
    }

    /** 回收工作区下多余的空会话（从未发送过消息），保留 [keepId]；保证列表最多一个空会话。 */
    suspend fun recycleEmptySessions(workspacePath: String, keepId: String? = null): Int {
        var count = 0
        chatSessionDao.getRootSessionsByWorkspaceOnce(workspacePath).forEach { session ->
            if (session.id != keepId && !agentMessageDao.hasMessages(session.id)) {
                deleteSession(session.id)
                count++
            }
        }
        return count
    }

    /**
     * 创建子代理会话，继承父会话的 provider/model/reasoningEffort/workspacePath。
     * @param title 子会话标题（由 task 描述派生）
     * @param parentId 父会话 id
     * @param subagentType 子代理类型 id（自定义 agent 名，或默认通用子代理标识）
     * @param providerId 覆盖 provider；null 表示继承父会话
     * @param model 覆盖模型；null 表示继承父会话
     * @param reasoningEffort 覆盖思考强度；null 表示继承父会话
     * @param mode 覆盖运行模式；null 表示继承父会话
     */
    fun newSubSessionEntity(
        title: String,
        parentId: String,
        parent: ChatSessionEntity,
        subagentType: String,
        providerId: String? = null,
        model: String? = null,
        reasoningEffort: String? = null,
        mode: AgentMode? = null
    ): ChatSessionEntity {
        val now = System.currentTimeMillis()
        return ChatSessionEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            workspacePath = parent.workspacePath,
            createdAt = now,
            updatedAt = now,
            // 默认继承父会话 mode：权限引擎按会话 mode 判定写拦截，默认 BUILD 会让 PLAN
            // 模式下派出的子代理绕过只读限制，反过来 AUTO 模式的子代理又会弹授权窗打扰用户。
            // 自定义子代理的 mode 只能更严（limitedBy），不能把父会话的权限放宽。
            mode = mode?.let { definitionMode ->
                val parentMode = runCatching { AgentMode.valueOf(parent.mode) }.getOrDefault(AgentMode.BUILD)
                definitionMode.limitedBy(parentMode).name
            } ?: parent.mode,
            providerId = providerId ?: parent.providerId,
            model = model ?: parent.model,
            reasoningEffort = reasoningEffort ?: parent.reasoningEffort,
            parentId = parentId,
            subagentType = subagentType
        )
    }

    suspend fun upsertSession(entity: ChatSessionEntity) {
        // 所有调用点都是首次落库，但先查一次主键，避免将来有更新型 upsert 被误报成新建。
        val alreadyExists = chatSessionDao.getById(entity.id) != null
        chatSessionDao.upsert(entity)
        if (!alreadyExists && createdSessionIds.add(entity.id)) {
            _createdSessions.tryEmit(entity.id)
        }
    }

    suspend fun updateTitle(sessionId: String, title: String) {
        chatSessionDao.updateTitle(sessionId, title)
    }

    suspend fun updatePinned(sessionId: String, pinned: Boolean) {
        chatSessionDao.updatePinned(sessionId, pinned)
    }

    suspend fun touch(sessionId: String, timestamp: Long) {
        chatSessionDao.touch(sessionId, timestamp)
    }

    suspend fun getSessionById(id: String): ChatSessionEntity? {
        return chatSessionDao.getById(id)
    }

    suspend fun updateMode(sessionId: String, mode: String) {
        val s = chatSessionDao.getById(sessionId) ?: return
        val newMode = runCatching { AgentMode.valueOf(mode) }.getOrNull() ?: return
        val currentMode = runCatching { AgentMode.valueOf(s.mode) }.getOrNull()
        // 用户手动进入 PLAN 时同样记下进入前的模式，退出 PLAN 时恢复（与 AI 自切保持同一套语义）。
        val modeBeforePlan = when {
            newMode == AgentMode.PLAN && currentMode != AgentMode.PLAN -> currentMode?.name
            newMode == AgentMode.PLAN -> s.modeBeforePlan
            else -> null
        }
        chatSessionDao.upsert(s.copy(mode = newMode.name, modeBeforePlan = modeBeforePlan))
    }

    suspend fun updateProviderModel(sessionId: String, providerId: String?, model: String?) {
        chatSessionDao.updateProviderModel(sessionId, providerId, model)
    }

    suspend fun updateReasoningEffort(sessionId: String, effort: String) {
        chatSessionDao.updateReasoningEffort(sessionId, effort)
    }

    suspend fun updateFastMode(sessionId: String, enabled: Boolean) {
        chatSessionDao.updateFastMode(sessionId, enabled)
    }

    suspend fun updateLastInputTokens(sessionId: String, tokens: Int) {
        chatSessionDao.updateLastInputTokens(sessionId, tokens)
    }

    suspend fun isSessionEmpty(sessionId: String): Boolean {
        return !agentMessageDao.hasMessages(sessionId)
    }
}
