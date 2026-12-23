package com.aharou.feature.agent.domain.runner

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.checkpoint.CheckpointManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.model.ModelIdentity
import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.agent.domain.model.WorkspaceRef
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.SubAgentConclusionJudge
import com.aharou.feature.agent.domain.subagent.SubAgentRun
import com.aharou.feature.agent.domain.subagent.SubAgentRunLifecycle
import com.aharou.feature.agent.domain.subagent.SubAgentRunRejectedException
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentResultInspector
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestionStore
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.agent.domain.workflow.AgentTurnTrigger
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.COMPACTION_FAILURE_TOOL_NAME
import com.aharou.feature.agent.presentation.SAMPLING_LOOP_TOOL_NAME
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ModelReasoningEffortRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [AgentTurnRunner.run] 的入参。 */
data class AgentTurnRequest(
    /** 落到哪个会话。界面传「当前会话」，语音通话传工作区里最近聊过的会话。 */
    val sessionId: String,
    /** 落库的用户消息文本。 */
    val text: String,
    /** 真正喂给模型的文本；默认与 [text] 相同。 */
    val modelRequest: String = text,
    val currentFile: String? = null,
    val selectedCode: String? = null,
    val projectRoot: String = "",
    val inputImages: List<AgentImage> = emptyList(),
    val inputAttachments: List<AgentAttachment> = emptyList(),
    /** 非用户手打的请求（斜杠命令、定时任务、后台通知合并等）：落 [text]、不动标题。 */
    val isAutoTrigger: Boolean = false,
    /** 这一轮由谁触发；只进事件归属与日志，不参与任何判定。 */
    val trigger: AgentTurnTrigger = AgentTurnTrigger.USER,
    /** 子代理等场景已预设标题，跳过首条消息的标题推导与生成。 */
    val skipTitleUpdate: Boolean = false,
    /**
     * 自动轮（[isAutoTrigger]=true）是否落库用户消息，默认 true；手打轮次永远落库。
     * 置 false 用于「调用方已先落过一条可见命令文本（如 /init）」的场景，避免同一轮落出两条用户消息。
     */
    val persistUserMessage: Boolean = true,
    val expectedSubAgentRunId: String? = null,
    val replayUserMessageId: String? = null,
)

/**
 * 一轮 agent 请求的编排：准备数据 → 跑 workflow → 把结果落库。
 *
 * 从 [com.aharou.feature.agent.presentation.AIAgentViewModel.executeAgentRequestStream] 抽出来，
 * 让聊天界面与语音通话（前台服务里跑，拿不到界面作用域的 ViewModel）共用同一套历史组装与落库
 * 语义，免得两边各写一份而逐渐分叉。
 *
 * 这里只碰数据——会话、消息、工具、事件；界面状态一概不碰，调用方拿到 [AgentEvent] 流
 * 自己决定怎么展示。
 *
 * 事件在落库**之前**转发给调用方：界面收到事件后会先清掉流式气泡，再轮到落库消息进列表，
 * 否则两者会短暂同屏并存。也正因如此，调用方在 collect 里不要做耗时操作，否则会拖住落库。
 */
@Singleton
class AgentTurnRunner @Inject constructor(
    private val agentWorkflow: AgentWorkflow,
    private val toolRegistry: ToolRegistry,
    private val chatSessionDao: ChatSessionDao,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val checkpointManager: CheckpointManager,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val subAgentEventBus: SubAgentEventBus,
    private val subAgentRunLifecycle: SubAgentRunLifecycle,
    private val subAgentWriteLease: SubAgentWriteLease,
    private val workspaceRepository: WorkspaceRepository,
    private val pendingQuestionStore: PendingUserQuestionStore,
    @param:ApplicationContext private val context: Context,
) {

    /** 标题生成这种「跑完再补」的活儿不该拖住本轮，丢到进程级 scope 里。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 当前工作区路径；工作区还没就绪时为空串。 */
    fun currentWorkspacePath(): String = workspaceRepository.current.value?.path.orEmpty()

    /**
     * 会话上一轮看到的工作区（只存进程内）。
     *
     * 切区后 `~/workspace` 背后的仓库换了，但历史消息里的路径与仓库名还是旧的，
     * 模型会当成现状。这里给每个会话留一个「上次看到的工作区」，本轮不一样就在系统提示末尾
     * 追加一段切换提示。不落库：重启 App 后无非是少一次提醒，不会误报成「刚切过」。
     */
    private val lastWorkspaceBySession = ConcurrentHashMap<String, WorkspaceRef>()

    private companion object {
        /** 会话→工作区记录的条数上限：超过就整体清空，仅防长期累积；正常会话数远小于此。 */
        const val MAX_TRACKED_WORKSPACES = 256
    }

    /** 工作区路径 → 带名称的标识；名称查不到（工作区列表还没加载）时只靠路径。 */
    private fun workspaceRef(path: String): WorkspaceRef =
        WorkspaceRef(
            name = workspaceRepository.workspaces.value.firstOrNull { it.path == path }?.name,
            path = path
        )

    /** 取该工作区最近聊过的会话，没有就建一个。不碰调用方的「当前会话」缓存。 */
    /**
     * 把「进程死掉后才作答」的提问答案补回会话。
     *
     * 这些答案已经没有协程在等，只能作为一条用户消息落库，模型本轮才看得到；
     * 不补的话用户看到自己的选择石沉大海。
     */
    private suspend fun flushAnsweredQuestions(sessionId: String) {
        val answered = pendingQuestionStore.takeAnswered(sessionId)
        if (answered.isEmpty()) return
        answered.forEach { item ->
            val text = buildString {
                append("[提问已作答]")
                item.answer.answers.forEach { a ->
                    append("\n问题：").append(a.question)
                    append("\n回答：").append(a.selected.joinToString("、"))
                    a.customText?.takeIf { it.isNotBlank() }?.let { append("（").append(it).append("）") }
                }
            }
            messagePersistenceUseCase.persist(sessionId, MessageRole.USER, text, id = UUID.randomUUID().toString())
        }
        messagePersistenceUseCase.invalidateHistory(sessionId)
    }

    suspend fun ensureSession(workspacePath: String): String {
        sessionUseCase.getMostRecentSessionOfWorkspace(workspacePath)?.let { return it.id }
        val entity = createSessionEntity(workspacePath)
        sessionUseCase.upsertSession(entity)
        return entity.id
    }

    /**
     * 新建会话实体并按「新会话默认模型」绑定 provider/model；未设置默认时回退全局 active provider。
     * 所有新建会话的入口（冷启动、新建、删除兜底、ensureSession）都走这里。
     */
    suspend fun createSessionEntity(workspacePath: String): ChatSessionEntity {
        val providerId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
        val model = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
        val effort = if (providerId != null && model != null) {
            modelReasoningEffortRepository.get(providerId, model) ?: ReasoningEffort.DEFAULT.name
        } else {
            ReasoningEffort.DEFAULT.name
        }
        return sessionUseCase.newSessionEntity(
            workspacePath = workspacePath,
            providerId = providerId,
            model = model,
            reasoningEffort = effort,
        )
    }

    /**
     * 跑一轮。冷流，collect 期间完成落库；调用方只消费事件用于展示。
     */
    fun run(turn: AgentTurnRequest): Flow<AgentEvent> = flow {
        val sessionId = turn.sessionId
        val initialSession = sessionUseCase.getSessionById(sessionId) ?: return@flow
        val parentId = initialSession.parentId
        val reservedRun = subAgentEventBus.currentRun(sessionId)?.takeIf { it.version == 0L }
        val run = try {
            parentId?.let { subAgentRunLifecycle.beginRun(sessionId, it, turn.expectedSubAgentRunId) }
        } catch (rejected: SubAgentRunRejectedException) {
            emit(AgentEvent.Failed(rejected.message.orEmpty(), rejected.reasonCode))
            return@flow
        } catch (error: Throwable) {
            if (reservedRun != null) withContext(NonCancellable) {
                try {
                    subAgentRunLifecycle.stopRun(sessionId, reservedRun.parentSessionId, expectedRun = reservedRun)
                } finally {
                    subAgentEventBus.releaseReserved(reservedRun)
                }
            }
            throw error
        }
        if (parentId != null && run == null) {
            emit(AgentEvent.Failed(context.getString(R.string.subagent_card_status_failed), "SUBAGENT_RUN_UNAVAILABLE"))
            return@flow
        }
        var terminalType = SubAgentEventType.FAILED
        var terminalError: String? = null
        try {

        // 兼容历史会话：尚未绑定 provider/model 的会话，发消息时固化下来，
        // 免得之后默认模型变动把已有会话带偏。
        val currentSession = sessionUseCase.getSessionById(sessionId)
        if (currentSession != null &&
            (currentSession.providerId.isNullOrBlank() || currentSession.model.isNullOrBlank())
        ) {
            val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId().takeIf { it.isNotBlank() }
            val defaultModel = defaultModelSettingsRepository.getDefaultModel().takeIf { it.isNotBlank() }
            if (defaultProviderId != null && defaultModel != null) {
                sessionUseCase.updateProviderModel(sessionId, defaultProviderId, defaultModel)
            }
        }

        // 进程死掉后才作答的提问先补回会话，否则模型看不到用户的选择。
        flushAnsweredQuestions(sessionId)
        // 必须在插入本次用户消息之前取历史：workflow 会自己把 userRequest 加进去，避免重复。
        val stored = messagePersistenceUseCase.buildHistory(sessionId, SessionUseCase.PENDING_TOOL_MARKER)
        // 重新生成复用原提问，不能把它既当历史又作为本次输入，或挪到旧回答之后。
        val replayId = turn.replayUserMessageId
        val history = if (replayId == null) stored else stored.filterNot { it is AgentMessage.UserMessage && it.id == replayId }
        val isFirst = history.isEmpty()

        val userMsgId = replayId ?: UUID.randomUUID().toString()
        if (replayId == null && !turn.isAutoTrigger) {
            messagePersistenceUseCase.persist(
                sessionId,
                MessageRole.USER,
                turn.text,
                id = userMsgId,
                attachments = turn.inputAttachments,
            )
            checkpointManager.createCheckpoint(sessionId, userMsgId, turn.text)
            if (isFirst && !turn.skipTitleUpdate) {
                sessionUseCase.updateTitle(sessionId, sessionUseCase.deriveTitle(turn.text))
                // 后台异步用 LLM 生成更贴切的标题替换临时标题；失败或取不到时保留临时标题
                scope.launch {
                    agentWorkflow.generateTitle(sessionId, turn.text)?.let { sessionUseCase.updateTitle(sessionId, it) }
                }
            }
        } else if (replayId == null && turn.persistUserMessage) {
            // 落用户可见文本（如 `/技能名 参数`）而非 modelRequest：技能正文只喂模型，不进聊天/历史。
            messagePersistenceUseCase.persist(
                sessionId,
                MessageRole.USER,
                turn.text,
                id = userMsgId,
                attachments = turn.inputAttachments,
            )
        }
        messagePersistenceUseCase.invalidateHistory(sessionId)
        sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())

        val sessionEntity = sessionUseCase.getSessionById(sessionId)
        val sessionDomain = sessionEntity?.toDomain()
        val mode = sessionDomain?.mode ?: AgentMode.BUILD
        // 子会话的 subagentType 存的是自定义 agent 名；能查到定义时提示词与工具集都按它组装。
        // 子会话的 subagentType 存的是自定义 agent 名；能查到定义时提示词与工具集都按它组装。
        // 定义来自目录扫描（远程模式经 SFTP），故切到 IO，避免阻塞主线程。
        val agentDefinition = withContext(Dispatchers.IO) {
            sessionEntity?.takeIf { it.parentId != null }
                ?.subagentType
                ?.let { agentDefinitionRepository.findIncludingDisabled(it) }
        }
        val isSub = sessionEntity?.parentId != null

        // 工作区：名称 + 路径一起给模型——`~/workspace` 是每个工作区都有的别名，光看它认不出是哪个仓库。
        // 调用方没给 projectRoot 时回退到会话绑定的工作区、再回退全局当前值：
        // ask_ai 这类投递不带 projectRoot，而工具执行用的是全局当前工作区，两边不一致会让
        // 系统提示说「未选择工作区」、命令却落在远程容器里。
        val effectiveProjectRoot = turn.projectRoot.takeIf { it.isNotBlank() }
            ?: sessionDomain?.workspacePath?.takeIf { it.isNotBlank() }
            ?: workspaceRepository.current.value?.path.orEmpty()
        val workspace = effectiveProjectRoot.takeIf { it.isNotBlank() }?.let(::workspaceRef)
        val previousWorkspace = workspace?.let { lastWorkspaceBySession.put(sessionId, it) }
        val switchedFrom =
            if (workspace != null && previousWorkspace != null && previousWorkspace.path != workspace.path) {
                previousWorkspace
            } else {
                null
            }
        if (lastWorkspaceBySession.size > MAX_TRACKED_WORKSPACES) lastWorkspaceBySession.clear()
        // 界面选中的工作区与会话绑定的不是同一个：本会话仍按自己绑定的那个执行，但要提醒模型别弄混。
        val selectedWorkspace = workspaceRepository.current.value
            ?.takeIf { workspace != null && it.path != workspace.path }
            ?.let { WorkspaceRef(it.name, it.path) }

        val agentContext = AgentContext(
            currentFile = turn.currentFile,
            selectedCode = turn.selectedCode,
            projectRoot = effectiveProjectRoot,
            language = turn.currentFile?.let { detectLanguage(it) },
            history = history,
            currentUserText = turn.text,
            inputImages = turn.inputImages,
            sessionId = sessionId,
            inputMessageId = userMsgId,
            lastInputTokens = sessionEntity?.lastInputTokens ?: 0,
            mode = mode,
            modeBeforePlan = sessionDomain?.modeBeforePlan,
            reasoningEffort = sessionDomain?.reasoningEffort?.apiValue,
            fastMode = sessionDomain?.fastMode ?: false,
            agentDefinition = agentDefinition,
            writePaths = subAgentWriteLease.pathsFor(sessionId),
            workspaceName = workspace?.name,
            workspaceSwitchedFrom = switchedFrom,
            selectedWorkspace = selectedWorkspace,
            turnTrigger = turn.trigger,
            // 模型身份：会话上就存着 provider / model，顺手带进上下文，供系统提示词注入。
            modelIdentity = sessionEntity?.model?.takeIf { it.isNotBlank() }
                ?.let { ModelIdentity(modelId = it, providerId = sessionEntity.providerId) },
        )

        val allTools = toolRegistry.getAvailableTools()
        val tools = when {
            agentDefinition != null -> {
                val allowed = agentDefinition.filterToolNames(allTools.map { it.name }).toSet()
                allTools.filter { it.name in allowed }
            }
            isSub -> allTools // 子代理可再派子代理，递归由 MAX_SUBAGENT_DEPTH 兜底
            else -> allTools.filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
        }

        // 工具参数预览：结束时只有部分事件带 argsPreview，缺失时回退到开始时记下的那份
        val toolArgsByMsgId = mutableMapOf<String, String>()

        // 预算用尽这类路径会先发 Failed 再发 Completed：只认第一个终态，
        // 否则父代理会收到两条同因通知（2026-10-05 实测）。
        var terminalEmitted = false
        agentWorkflow.executeEvents(
            userRequest = turn.modelRequest,
            context = agentContext,
            tools = tools,
            trigger = turn.trigger,
        ).collect { event ->
            // 先转发、后落库：调用方先清流式气泡，落库消息才不会与它同屏并存。
            emit(if (event is AgentEvent.ToolCallFinished && event.cacheImages.isNotEmpty()) event.copy(cacheImages = emptyList()) else event)
            when (event) {
                is AgentEvent.CompactionFailed -> {
                    // 落库为无配对的 TOOL 消息：界面渲染失败卡片，buildHistory 回放时自动丢弃
                    messagePersistenceUseCase.persist(
                        sessionId,
                        MessageRole.TOOL,
                        event.reason,
                        toolName = COMPACTION_FAILURE_TOOL_NAME,
                        isError = true,
                    )
                }

                is AgentEvent.SamplingLoopDetected -> {
                    // 与压缩失败同构：无配对 toolCallId 的 TOOL 记录，界面渲染成一行提示、回放时丢弃。
                    // 正文被截断时用户只看到内容断在半截，这条把原因说清楚。
                    messagePersistenceUseCase.persist(
                        sessionId,
                        MessageRole.TOOL,
                        context.getString(R.string.chat_sampling_loop_stopped),
                        toolName = SAMPLING_LOOP_TOOL_NAME,
                    )
                }

                is AgentEvent.AssistantText -> {
                    val normalized = if (event.content.hasVisibleContent()) event.content else ""
                    val reasoning = event.reasoning.takeIf { it.hasVisibleContent() }
                    messagePersistenceUseCase.persist(
                        sessionId,
                        MessageRole.ASSISTANT,
                        normalized,
                        id = event.messageId.ifBlank { UUID.randomUUID().toString() },
                        toolCalls = event.toolCalls,
                        reasoning = reasoning,
                        signature = event.signature.ifEmpty { null },
                        thinkingBlocksJson = event.thinkingBlocksJson.ifEmpty { null },
                        attachments = event.attachments,
                        inputTokens = event.inputTokens,
                        outputTokens = event.outputTokens,
                        cachedInputTokens = event.cachedInputTokens,
                    )
                    if (event.inputTokens > 0 || event.outputTokens > 0) {
                        // 同步写库：工具循环下一轮 CallLlm 前会重读 lastInputTokens 判断压缩，
                        // 异步写库可能读到压缩前的旧大值导致重复触发压缩。
                        runCatching {
                            chatSessionDao.addTokenUsage(sessionId, event.inputTokens, event.outputTokens)
                            if (event.inputTokens > 0) {
                                chatSessionDao.updateLastInputTokens(sessionId, event.inputTokens)
                            }
                        }
                    }
                    event.persisted?.complete(Unit)
                }

                is AgentEvent.ToolCallStarted -> {
                    val msgId = "tool_${event.id}"
                    toolArgsByMsgId[msgId] = event.argsPreview
                    messagePersistenceUseCase.persist(
                        sessionId,
                        MessageRole.TOOL,
                        "${SessionUseCase.PENDING_TOOL_MARKER} " +
                            context.getString(R.string.agent_tool_executing, event.toolName),
                        id = msgId,
                        toolCallId = event.id,
                        toolName = event.toolName,
                        toolArgs = event.argsPreview,
                        isError = false,
                    )
                }

                is AgentEvent.ToolCallFinished -> {
                    val msgId = "tool_${event.id}"
                    messagePersistenceUseCase.persist(
                        sessionId,
                        MessageRole.TOOL,
                        event.result,
                        id = msgId,
                        toolCallId = event.id,
                        toolName = event.toolName,
                        toolArgs = event.argsPreview ?: toolArgsByMsgId[msgId],
                        isError = event.isError,
                        attachments = event.attachments,
                        toolImages = event.cacheImages,
                    )
                    toolArgsByMsgId.remove(msgId)
                    event.persisted?.complete(Unit)
                }

                is AgentEvent.Failed -> if (isSub && !terminalEmitted) {
                    terminalEmitted = true
                    terminalType = SubAgentEventType.FAILED
                    terminalError = event.error
                }

                AgentEvent.Completed -> if (isSub && !terminalEmitted) {
                    terminalEmitted = true
                    terminalType = SubAgentEventType.COMPLETED
                }

                else -> Unit
            }
        }

        sessionUseCase.touch(sessionId, messagePersistenceUseCase.nextTimestamp())
        } catch (cancelled: CancellationException) {
            terminalType = SubAgentEventType.STOPPED
            throw cancelled
        } catch (error: Throwable) {
            terminalType = SubAgentEventType.FAILED
            terminalError = error.message
            throw error
        } finally {
            if (run != null) withContext(NonCancellable) {
                try {
                    emitSubAgentFinished(run, terminalType, terminalError)
                } finally {
                    subAgentEventBus.releaseRun(run)
                }
            }
        }
    }

    /**
     * 子代理收尾：一次检查同时拿到终态文本与“是否被交付判定接受”，
     * 随事件发给父代理——免得父代理不主动 `task(read)` 就看不到「说完成、实则没落盘」。
     * 失败路径把错误信息并在终态文本前面。
     */
    private suspend fun emitSubAgentFinished(run: SubAgentRun, type: SubAgentEventType, error: String?) {
        if (!subAgentEventBus.isCurrentRun(run)) return
        val sessionId = run.sessionId
        val result = runCatching {
            SubAgentResultInspector.inspect(sessionId, messagePersistenceUseCase.getMessagesOnce(sessionId))
        }.getOrNull()
        val outcome = if (type == SubAgentEventType.COMPLETED && !error.isNullOrBlank()) SubAgentEventType.FAILED else type
        val blocker = SubAgentConclusionJudge.runtimeBlocker(outcome)
        val checked = result?.withRuntime(blocker)
        val detail = buildString {
            error?.takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
            append(checked?.renderDetail() ?: "终止状态：${blocker?.termination?.name ?: "UNVERIFIED"}\n交付判定：未交付")
        }
        subAgentRunLifecycle.finishRun(
            run = run,
            type = outcome,
            detail = detail,
            accepted = checked?.verdict?.accepted == true,
        )
    }

    private fun detectLanguage(filePath: String): String =
        when (filePath.substringAfterLast(".").lowercase()) {
            "kt", "kotlin" -> "kotlin"
            "java" -> "java"
            "dart" -> "dart"
            "py" -> "python"
            "js" -> "javascript"
            "ts" -> "typescript"
            "tsx" -> "typescript"
            "jsx" -> "javascript"
            "go" -> "go"
            "rs" -> "rust"
            else -> "text"
        }
}
