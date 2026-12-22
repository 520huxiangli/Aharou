package com.aharou.feature.agent.domain.workflow

import android.os.SystemClock
import android.util.Base64
import com.aharou.core.util.FileLogger
import com.aharou.core.util.runCancellationSafeTail
import com.aharou.feature.agent.domain.privacy.SessionOutboundMaskers
import com.aharou.feature.agent.domain.privacy.maskIfNeeded
import com.aharou.feature.agent.domain.privacy.maskedForOutbound
import com.aharou.feature.agent.domain.privacy.outboundMaskerOrNull
import com.aharou.feature.agent.domain.privacy.restoreIfNeeded
import com.aharou.feature.agent.domain.privacy.restoredFromOutbound
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.provider.ProviderInstanceFactory
import com.aharou.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aharou.feature.agent.data.local.dao.LlmCallRecordDao
import com.aharou.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aharou.feature.agent.data.remote.anthropic.AnthropicApi
import com.aharou.feature.agent.data.remote.gemini.GeminiApi
import com.aharou.feature.agent.data.remote.openai.OpenAIApi
import com.aharou.feature.agent.domain.memory.MemoryCompactor
import com.aharou.feature.agent.domain.memory.MemoryCurator
import com.aharou.feature.agent.domain.memory.MemoryScope
import dagger.Lazy
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.isExplicitContinuation
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.notification.AgentEventInjector
import com.aharou.feature.agent.domain.notification.AgentNotificationCenter
import com.aharou.feature.agent.domain.notification.AgentNotificationKind
import com.aharou.feature.agent.domain.notification.PendingNotification
import com.aharou.feature.agent.domain.ocr.TesseractOcrEngine
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.checkpoint.CheckpointManager
import com.aharou.feature.agent.domain.permission.PermissionChoice
import com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aharou.feature.agent.domain.receipt.ToolCallReceiptRepository
import com.aharou.feature.agent.domain.prompt.SessionMemoryMode
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider
import com.aharou.feature.agent.domain.prompt.TurnPrompt
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.messageCachedInputTokens
import com.aharou.feature.agent.domain.provider.ProviderFailoverCoordinator
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.PendingPermissionBatch
import com.aharou.feature.agent.domain.tool.StreamingAgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.TOOL_CALL_ARGUMENT_MISMATCH_CODE
import com.aharou.feature.agent.domain.tool.ToolCallIdempotencyStore
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.aharou.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aharou.feature.agent.domain.tool.ToolPermissionManager
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.ToolOutputStore
import com.aharou.feature.agent.domain.tool.ToolStreamEvent
import com.aharou.feature.agent.domain.tool.modelToolResultText
import com.aharou.feature.agent.domain.tool.toTransportString
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.vault.VaultRepository
import com.aharou.feature.vault.execArgs
import com.aharou.feature.vault.redactWith
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.ProviderKeyRotator
import com.aharou.feature.settings.data.repository.TitleModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.remotedevice.domain.RemoteDeviceSettings
import com.aharou.feature.agent.domain.provider.AnthropicAdapter
import com.aharou.feature.agent.domain.provider.GeminiAdapter
import com.aharou.feature.agent.domain.middleware.applyProviderMiddleware
import com.aharou.feature.agent.domain.provider.isKeySwitchFailure
import com.aharou.feature.agent.domain.provider.isQuotaExhausted
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.ModelContextPolicy
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.agent.domain.provider.isContextOverflow
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.UUID
import javax.inject.Inject

/**
 * 阶段三重构 (完全版)：基于不可变状态 (Immutable State) 与 MVI 架构的 Agent 工作流引擎。
 * 通过定义明确的 AgentSessionState, AgentAction 与 AgentSideEffect，
 * 采用 Reducer 来进行状态扭转，将纯函数的业务逻辑与带有副作用的外部环境操作完全解耦。
 */
class StatefulAgentWorkflow @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val aiProviderRepository: AIProviderRepository,
    private val openAIApi: OpenAIApi,
    private val anthropicApi: AnthropicApi,
    private val geminiApi: GeminiApi,
    private val promptProvider: SystemPromptProvider,
    private val permissionManager: ToolPermissionManager,
    private val remoteDeviceSettings: RemoteDeviceSettings,
    private val policyEngine: ToolPermissionPolicyEngine,
    private val contextCompactor: ContextCompactor,
    private val planApprovalManager: PlanApprovalManager,
    private val toolOutputStore: ToolOutputStore,
    private val modelMetadataService: ModelMetadataService,
    private val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    private val titleModelSettingsRepository: TitleModelSettingsRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val checkpointManager: CheckpointManager,
    private val llmCallRecordDao: LlmCallRecordDao,
    private val keyRotator: ProviderKeyRotator,
    private val generatedImagePersister: GeneratedImagePersister,
    private val failoverCoordinator: ProviderFailoverCoordinator,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val eventInjector: AgentEventInjector,
    private val memoryCurator: MemoryCurator,
    private val fileAccess: FileAccessProvider,
    private val receiptRepository: ToolCallReceiptRepository,
    private val ocrEngine: TesseractOcrEngine,
    private val vault: VaultRepository, private val reminderEngine: com.aharou.feature.agent.domain.reminder.ReminderEngine,
    private val memoryCompactor: Lazy<MemoryCompactor>, // Lazy 断环：MemoryCompactor 自己依赖 AgentWorkflow
    private val idempotencyStore: ToolCallIdempotencyStore,
    private val evidenceLedger: com.aharou.feature.agent.domain.verify.EvidenceLedger = com.aharou.feature.agent.domain.verify.EvidenceLedger(),
    private val providerInstanceFactory: ProviderInstanceFactory? = null,
    private val mcpManager: McpManager? = null
) : AgentWorkflow {

    private val verificationHook = com.aharou.feature.agent.domain.verify.TurnVerificationHook(evidenceLedger)
    private val sessionOutboundMaskers = SessionOutboundMaskers()
    private val fallbackLimiter = ProviderRequestConcurrencyLimiter()
    private val fallbackOkHttpClient by lazy { okhttp3.OkHttpClient.Builder().build() }
    private val effectiveProviderFactory: ProviderInstanceFactory by lazy {
        providerInstanceFactory ?: ProviderInstanceFactory(
            openAIApi, fallbackOkHttpClient, anthropicApi, geminiApi,
            keyRotator, modelMetadataService, generalSettingsRepository, fallbackLimiter
        )
    }

    /** 卡死提示文案：从 prompts 文件读一次并缓存，用户可编辑该文件定制。 */
    private val stuckNudgeText: String by lazy { promptProvider.resolvePrompt(STUCK_NUDGE_FILE) }

    internal companion object {
        const val TAG = "StatefulAgentWorkflow"
        private val usageCheckpoints = TurnCache<UsageCheckpoint>()
        const val LIVE_TAIL_CHARS = 20_000
        internal fun AgentEvent.AssistantText.hasSnapshotData(): Boolean =
            content.isNotEmpty() || reasoning.isNotBlank() || toolCalls.isNotEmpty() || signature.isNotBlank() ||
                thinkingBlocksJson.isNotBlank() || attachments.isNotEmpty() || inputTokens > 0 || outputTokens > 0 || cachedInputTokens > 0
        internal fun AgentEvent.AssistantText.persistenceConfirmed(): Boolean =
            persisted?.let { it.isCompleted && !it.isCancelled } == true
        const val PERSIST_WAIT_MS = 15_000L
        const val PROGRESS_INTERVAL_MS = 250L
        const val USER_REJECTED_CODE = "USER_REJECTED"

        /** 模型调用了不在本次运行允许清单里的工具：不执行，直接回错误结果。 */
        const val TOOL_NOT_ALLOWED_CODE = "TOOL_NOT_ALLOWED"
        const val TITLE_GENERATOR_FILE = "agent/title-generator.md"
        const val TITLE_MAX_CHARS = 50
        const val COMMIT_GENERATOR_FILE = "agent/commit-generator.md"
        /** 模式提醒提示词：复用 prompts 目录文件（用户可自定义覆盖），切换时随消息注入而非进 system。 */
        const val MODE_REMINDER_PLAN_FILE = "agent/plan-mode.md"
        const val MODE_REMINDER_AUTO_FILE = "agent/auto-mode.md"
        /** 卡死提示：连续重复同一动作时注入给模型（用户可编辑该文件定制文案）。 */
        const val STUCK_NUDGE_FILE = "agent/stuck-nudge.md"
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")
        /** 模型直出图片落盘目录（与 GenerateImageTool 保持一致）。 */
    }

    /**
     * 每会话「上次已注入模式提醒的模式」。模式提醒只在变化时注入，避免每轮把同一段文本
     * 重复拼到最新用户消息上——那样下一轮重建历史时该位置（Anthropic 缓存断点）内容不一致，
     * 会白白丢掉一段前缀缓存。进程内缓存，重启后首轮再注入一次（无害）。
     */
    private val lastInjectedMode = java.util.concurrent.ConcurrentHashMap<String, AgentMode>()

    /** 不可变状态树 */
    data class AgentSessionState(
        val messages: List<AgentMessage> = emptyList(),
        val iterations: Int = 0,
        val isFinished: Boolean = false,
        val error: String? = null,
        /** 错误类型码（如服务端 stop_reason），供 UI 换成本地化文案；null 表示直接展示 [error]。 */
        val errorCode: String? = null,
        /** 本批模型返回的 toolCalls（原始顺序，用于最后按序组装 tool 响应） */
        val batchToolCalls: List<ToolCall> = emptyList(),
        /** 待请求权限的 toolCall（逐个弹窗收集） */
        val pendingPermissionCalls: List<ToolCall> = emptyList(),
        /** 已批准、待并行执行的 toolCall */
        val approvedToolCalls: List<ToolCall> = emptyList(),
        /** 被策略/系统拒绝（非用户拒绝）的 tool 结果，key = toolCall.id */
        val rejectedToolResults: Map<String, ToolBatchResult> = emptyMap(),
        val totalToolCalls: Int = 0,
        val turnEndReminderSent: Boolean = false,
        val continuationInputId: String? = null
    )

    /** 改变状态的动作 (Action) */
    sealed interface AgentAction {
        data class InitRequest(val initialMessages: List<AgentMessage>) : AgentAction
        data class LlmResponse(val response: AIResponse, val messageId: String) : AgentAction
        data class LlmError(val error: String, val reasonCode: String? = null) : AgentAction
        /**
         * 整批权限评估完成：[approved] 为可执行集（策略放行 + 用户放行），[rejectedResults] 为策略拒绝项；
         * [userRejected]=true 表示用户拒绝了本批（含「全部拒绝」），整批取消。
         */
        data class PermissionBatchEvaluated(
            val approved: List<ToolCall>,
            val rejectedResults: Map<String, ToolBatchResult>,
            val userRejected: Boolean = false
        ) : AgentAction
        data class ToolBatchFinished(val results: List<ToolBatchResult>) : AgentAction
        data class ToolBatchRejected(val results: List<ToolBatchResult>, val finish: Boolean) : AgentAction
    }

    /** 批量工具执行结果：携带 toolCall 元信息，供最后按原始顺序组装 ToolResultMessage。 */
    data class ToolBatchResult(
        val id: String,
        val toolName: String,
        val result: String,
        val isError: Boolean,
        /** 仅 sendFile 等展示型工具：随结果附带的文件卡片元数据，供 UI 渲染，不回放进模型上下文。 */
        val attachments: List<AgentAttachment> = emptyList(),
        val images: List<AgentImage> = emptyList()
    )

    /** 需要在外部环境中执行的副作用 (SideEffect) */
    sealed interface AgentSideEffect {
        object CallLlm : AgentSideEffect
        data class PersistUser(val message: AgentMessage.UserMessage) : AgentSideEffect
        /** 一次回合的全部 tool_call 合并成「一个提案批量审批」。 */
        data class RequestPermissionBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
        /** 批量并行执行已批准的工具；传入空列表表示本批无工具可执行，直接进入收尾。 */
        data class ExecuteToolBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
        data class RejectToolBatch(
            val toolCalls: List<ToolCall>, val message: String, val code: String, val finish: Boolean,
            val previousResults: Map<String, ToolBatchResult> = emptyMap()
        ) : AgentSideEffect
    }

    private suspend fun getEffectiveProvider(sessionId: String?): AIProvider {
        val config = resolveProviderConfig(sessionId)
            ?: throw IllegalStateException("尚未配置 AI 供应商，请到设置中添加并选择一个")
        if (!config.hasUsableApiKey) throw IllegalStateException("「${config.name}」未填写 API Key")
        if (config.effectiveModel.isBlank()) throw IllegalStateException("「${config.name}」未选择模型")
        return createStandaloneProvider(config, sessionId)
    }

    /**
     * 解析当前生效的 provider 配置：优先用 session 绑定的 providerId/model，回退全局 active provider。
     * session 绑定的 provider 不存在或已禁用时回退全局，保证老会话与异常数据不中断。
     */
    private suspend fun resolveProviderConfig(sessionId: String?): AIProviderConfig? {
        // 回退覆盖优先：主供应商已因额度/鉴权/限流失败过，不要每轮再撞一次
        failoverCoordinator.overrideConfig(sessionId)?.let { return it }
        if (sessionId != null) {
            val session = sessionUseCase.getSessionById(sessionId)
            val boundProviderId = session?.providerId
            val boundModel = session?.model
            if (!boundProviderId.isNullOrBlank()) {
                val config = aiProviderRepository.getProviderById(boundProviderId)
                if (config != null && config.isEnabled && config.hasUsableApiKey) {
                    // 绑定的模型可能已被移出该 provider 的模型列表，此时绑定失效、继续往下回退默认模型
                    if (boundModel.isNullOrBlank()) return config
                    if (boundModel in config.models) return config.copy(selectedModel = boundModel)
                }
            }
        }
        // 回退：新会话默认模型（主页空会话中选择后记忆）；未设置则返回 null，由调用方报错引导。
        val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId()
        val defaultModel = defaultModelSettingsRepository.getDefaultModel()
        if (defaultProviderId.isNotBlank() && defaultModel.isNotBlank()) {
            val config = aiProviderRepository.getProviderById(defaultProviderId)
            if (config != null && config.isEnabled && config.hasUsableApiKey && defaultModel in config.models) {
                return config.copy(selectedModel = defaultModel)
            }
        }
        return null
    }

    override suspend fun compactSession(sessionId: String, onEvent: suspend (AgentEvent) -> Unit): Boolean {
        val config = resolveProviderConfig(sessionId)
            ?: throw IllegalStateException("尚未配置 AI 供应商，请到设置中添加并选择一个")
        if (!config.hasUsableApiKey) throw IllegalStateException("「${config.name}」未填写 API Key")
        if (config.effectiveModel.isBlank()) throw IllegalStateException("「${config.name}」未选择模型")
        val provider = createStandaloneProvider(config, sessionId)
        val history = messagePersistenceUseCase.buildHistory(sessionId, "__manual_compress__")
        if (history.size <= 2) return false
        val session = sessionUseCase.getSessionById(sessionId)
        val domain = session?.toDomain()
        val definition = session?.takeIf { it.parentId != null }?.subagentType
            ?.let { promptProvider.findAgentDefinitionIncludingDisabled(it) }
        val context = AgentContext(null, null, session?.workspacePath.orEmpty(), null,
            history = history, sessionId = sessionId, mode = domain?.mode ?: AgentMode.BUILD,
            modeBeforePlan = domain?.modeBeforePlan, reasoningEffort = domain?.reasoningEffort?.apiValue, fastMode = domain?.fastMode ?: false,
            lastInputTokens = session?.lastInputTokens ?: 0, agentDefinition = definition)
        val allTools = toolRegistry.getAvailableTools()
        val baseTools = when {
            definition != null -> definition.filterToolNames(allTools.map { it.name }).toSet()
                .let { allowed -> allTools.filter { it.name in allowed } }
            session?.parentId != null -> allTools // 子代理可再派子代理，递归由 MAX_SUBAGENT_DEPTH 兜底
            else -> allTools.filterNot { it.name == AgentDefinition.PARENT_MESSAGE_TOOL }
        }
        val tools = resolveWorkspaceScopedTools(baseTools, context.projectRoot, definition, mcpManager, toolRegistry)
        val compactionProvider = resolveCompactionFallbackProvider(sessionId) ?: provider
        try {
            val reuseMainPrefix = compactionProvider.providerId == provider.providerId && compactionProvider.model == provider.model
            return contextCompactor.compactIfNeeded(history, compactionProvider, sessionId, force = true, windowProvider = provider,
                systemPrompt = if (reuseMainPrefix) appendMiddlewarePrompt(provider.providerId, withContext(Dispatchers.IO) { promptProvider.build(context, consumeInbox = false) }) else "",
                tools = if (reuseMainPrefix) toolRegistry.requestTools(tools, context) else emptyList(), onEvent = onEvent).compacted
        } finally {
            closeProvidersSafely(listOf(provider, compactionProvider))
        }
    }

    /** 统一委托 [ProviderInstanceFactory] 装配独立 [AIProvider]，接通并发限流、全局 OkHttpClient 与 WebSocket 开关。 */
    private suspend fun createStandaloneProvider(config: AIProviderConfig, sessionId: String?): AIProvider =
        effectiveProviderFactory.create(config, sessionId)

    private suspend fun closeProvidersSafely(providers: Collection<AIProvider>) {
        if (providers.isEmpty()) return
        runCancellationSafeTail {
            providers.distinct().forEach { p -> runCatching { p.close() } }
        }
    }

    /** 中间件注入的系统提示：按供应商配置追加，取不到配置就原样返回。 */
    private suspend fun appendMiddlewarePrompt(providerId: String, systemPrompt: String): String {
        val config = aiProviderRepository.getProviderById(providerId) ?: return systemPrompt
        return applyProviderMiddleware(
            config.requestMiddleware, config.id, config.type.name, config.effectiveModel, systemPrompt
        ).systemPrompt
    }

    override fun executeEvents(userRequest: String, context: AgentContext, tools: List<AgentTool>): Flow<AgentEvent> =
        executeEvents(userRequest, context, tools, AgentTurnTrigger.UNKNOWN)

    override fun executeEvents(
        userRequest: String,
        context: AgentContext,
        tools: List<AgentTool>,
        trigger: AgentTurnTrigger
    ): Flow<AgentEvent> = channelFlow {
        toolRegistry.withTurn(context) { runAgentLoop(userRequest, context, tools) { send(it) } }
    }.attributedToTurn(context.sessionId, trigger)

    /**
     * Agent 主循环：初始化运行期上下文，然后反复「取动作 → Reducer → 执行副作用」，
     * 直到流程结束或动作队列排空。
     *
     * 之所以自成一函数：原先整段（含每次 LLM 调用、每批工具执行）都写在 executeEvents 的
     * channelFlow 闭包里，编译出的协程状态机 invokeSuspend 有十万量级指令；ART 对这么大的
     * 方法会放弃 JIT、只能解释执行，在「流式中点停止」的取消展开路径上直接 native abort。
     * 拆开后主循环只保留调度骨架，重活各自落在独立函数里，每个状态机都小到能正常跑。
     */
    private suspend fun runAgentLoop(
        userRequest: String,
        context: AgentContext,
        tools: List<AgentTool>,
        emit: suspend (AgentEvent) -> Unit
    ) {
        val telemetry = AgentTurnTelemetry.begin(context.sessionId, context.mode.name, tools.size, context.history.size)
        var currentContext = context
        val continuing = context.inputImages.isEmpty() && isExplicitContinuation(context.currentUserText)
        var state = AgentSessionState(continuationInputId = context.inputMessageId.takeIf { continuing })
        val currentTools = resolveWorkspaceScopedTools(tools, context.projectRoot, context.agentDefinition, mcpManager, toolRegistry)
        // 只取当前运行允许的工具，不回退到全量注册表。
        val toolsByName = currentTools.associateBy { it.name }
        val actionQueue = ArrayDeque<AgentAction>()
        val modeReminder = takeModeReminderIfChanged(currentContext.sessionId, currentContext.mode)
        val input = AgentMessage.UserMessage(
            id = context.inputMessageId, images = context.inputImages,
            content = if (modeReminder == null) userRequest else "$userRequest\n\n$modeReminder"
        )
        actionQueue.addLast(AgentAction.InitRequest(context.history + input))
        val ownedProviders = java.util.Collections.synchronizedSet(LinkedHashSet<AIProvider>())
        try {
            val promptStartedNs = System.nanoTime()
            FileLogger.memoryCheckpoint(TAG, "prompt.start", details = "operation=$promptStartedNs")
            val turnPrompt = withContext(Dispatchers.IO) { TurnPrompt(promptProvider, currentContext) }
            FileLogger.memoryCheckpoint(TAG, "prompt.ready", elapsedMs = (System.nanoTime() - promptStartedNs) / 1_000_000,
                details = "operation=$promptStartedNs promptChars=${turnPrompt.system.length}")
            val aiProvider = getEffectiveProvider(currentContext.sessionId).also { ownedProviders.add(it) }
            val metadata = modelMetadataService.resolve(aiProvider.providerId, when (aiProvider) {
                is AnthropicAdapter -> ProviderType.ANTHROPIC
                is GeminiAdapter -> ProviderType.GEMINI
                else -> ProviderType.OPENAI
            }, aiProvider.model)
            val inputBudget = ModelContextPolicy.effectiveInputBudget(metadata)
            if (aiProvider is AnthropicAdapter) {
                aiProvider.maxOutputTokens = ModelContextPolicy.outputReserveTokens(metadata)
            }
            val historyStartedNs = System.nanoTime()
            FileLogger.memoryCheckpoint(TAG, "history.start", details = "operation=$historyStartedNs")
            val llmBudget = LlmCallBudgetState(usageCheckpoints)
            telemetry.historyReady(turnPrompt.system.length, currentTools.size, currentContext.history.size)
            FileLogger.memoryCheckpoint(TAG, "history.ready", elapsedMs = (System.nanoTime() - historyStartedNs) / 1_000_000,
                details = "operation=$historyStartedNs messages=${currentContext.history.size} tools=${currentTools.size}")

            while (!state.isFinished && actionQueue.isNotEmpty()) {
                if (consumeUserInterrupt(currentContext.sessionId)) {
                    FileLogger.i(TAG, "收到用户打断，本轮到此为止")
                    actionQueue.clear()
                    break
                }
                val action = actionQueue.removeFirst()
                val reminder = if (state.turnEndReminderSent) null else reminderEngine.turnEndReminder(
                    state.messages, currentContext.projectRoot, action, currentContext.inputMessageId)
                val (newState, effects) = reduce(state, action, stuckNudgeText, reminder)
                state = newState

                for (effect in effects) {
                    when (effect) {
                        is AgentSideEffect.PersistUser -> {
                            currentContext.sessionId?.let { sessionId ->
                                messagePersistenceUseCase.persist(sessionId, com.aharou.feature.agent.presentation.MessageRole.USER,
                                    effect.message.content, id = effect.message.id)
                                messagePersistenceUseCase.invalidateHistory(sessionId)
                            }
                        }
                        is AgentSideEffect.CallLlm -> {
                            state = executeLlmEffect(
                                initialState = state,
                                currentContext = currentContext,
                                currentTools = currentTools,
                                turnPrompt = turnPrompt,
                                aiProvider = aiProvider,
                                ownedProviders = ownedProviders,
                                inputBudget = inputBudget,
                                modelMetadata = metadata,
                                budget = llmBudget,
                                actionQueue = actionQueue,
                                emit = emit,
                                telemetry = telemetry
                            )
                        }
                        is AgentSideEffect.RequestPermissionBatch -> {
                            handlePermissionBatchEffect(
                                toolCalls = effect.toolCalls,
                                currentContext = currentContext,
                                toolsByName = toolsByName,
                                actionQueue = actionQueue,
                                emit = emit
                            )
                        }
                        is AgentSideEffect.RejectToolBatch -> {
                            val results = effect.toolCalls.map { call ->
                                effect.previousResults[call.id]?.let { return@map it }
                                val result = toolError(call, effect.message, effect.code)
                                emit(AgentEvent.ToolCallFinished(call.id, call.name, result, true))
                                ToolBatchResult(call.id, call.name, result, true)
                            }
                            actionQueue.addLast(AgentAction.ToolBatchRejected(results, effect.finish))
                        }
                        is AgentSideEffect.ExecuteToolBatch -> {
                            currentContext = executeToolBatchEffect(
                                toolCalls = effect.toolCalls,
                                initialContext = currentContext,
                                toolsByName = toolsByName,
                                actionQueue = actionQueue,
                                emit = emit,
                                telemetry = telemetry
                            )
                        }
                    }
                }
            }

            state.error?.let {
                telemetry.fail(it, state.errorCode, state.iterations)
                emit(AgentEvent.Failed(it, state.errorCode))
            }
            verificationHook.checkTurnEnd(currentContext.sessionId, state.messages, state.error != null)
            if (state.error == null) telemetry.end(state.iterations, state.totalToolCalls)
            emit(AgentEvent.Completed)
        } finally {
            // 轮次结束释放本轮自建及 failover/compaction 产生的所有 Provider（关闭可能持有的 Responses WebSocket 长连接）。
            closeProvidersSafely(ownedProviders)
        }
    }

    /** 会话是否收到了「用户打断」：peek 到就打勾并 ack 掉（一次性消费），主循环与收流两处共用。 */
    private fun consumeUserInterrupt(sessionId: String?): Boolean {
        if (sessionId == null) return false
        val hits = agentNotificationCenter.peek(sessionId)
            .filter { it.kind == AgentNotificationKind.USER_INTERRUPT }
        if (hits.isEmpty()) return false
        agentNotificationCenter.ack(sessionId, hits.map { it.seq })
        return true
    }

    private suspend fun executeLlmEffect(
        initialState: AgentSessionState,
        currentContext: AgentContext,
        currentTools: List<AgentTool>,
        turnPrompt: TurnPrompt,
        aiProvider: AIProvider,
        ownedProviders: MutableSet<AIProvider>,
        inputBudget: Int,
        modelMetadata: ModelMetadata,
        budget: LlmCallBudgetState,
        actionQueue: ArrayDeque<AgentAction>,
        emit: suspend (AgentEvent) -> Unit,
        telemetry: AgentTurnTelemetry
    ): AgentSessionState {
        var state = initialState
        val providerInUse = aiProvider
        val promptTools = toolRegistry.requestTools(currentTools, currentContext)
        val compactionProvider = resolveCompactionFallbackProvider(currentContext.sessionId)
            ?.also { ownedProviders.add(it) } ?: providerInUse
        val reuseMainPrefix = compactionProvider.providerId == providerInUse.providerId && compactionProvider.model == providerInUse.model
        val supportsVision = activeModelSupportsVision(currentContext.sessionId)
        val ocrEnabled = !supportsVision && generalSettingsRepository.ocrForTextOnlyModels()
        val masked = generalSettingsRepository.privacyMaskingEnabled()
        val scope = TurnScope.forSession(currentContext.sessionId, providerInUse.providerId, providerInUse.model)
        var history = state.messages
        var compact = !budget.compactionAttemptFailed
        while (true) {
            val prefix = withContext(Dispatchers.IO) { turnPrompt.refresh(currentContext) }
            val requestSystemPrompt = appendMiddlewarePrompt(providerInUse.providerId, turnPrompt.system)
            val projector = RequestProjector(requestSystemPrompt, promptTools, supportsVision, ocrEnabled, ocrEngine,
                generalSettingsRepository.contextTrimRounds(), prefix)
            val memory = withContext(Dispatchers.IO) { promptProvider.requestMemory(currentContext) }
            budget.initialize(currentContext, projector, memory, scope, history, masked)
            var projection = projector.project(history, memory)
            val beforeTrim = projection.breakdown.total
            val calibratedBeforeTrim = budget.baselineUsage > 0
            if (!turnPrompt.current(currentContext)) continue
            if (compact) {
                compact = false
                telemetry.compactionStart()
                val compaction = contextCompactor.compactIfNeeded(history, compactionProvider, currentContext.sessionId,
                    windowProvider = aiProvider, systemPrompt = if (reuseMainPrefix) requestSystemPrompt else "", tools = if (reuseMainPrefix) promptTools else emptyList(),
                    currentInputTokens = ContextTokenEstimator.forCompactionTrigger(beforeTrim, budget.baselineEstimate, budget.baselineUsage)) { event ->
                    if (event is AgentEvent.CompactionFailed) budget.compactionAttemptFailed = true
                    emit(event)
                }
                telemetry.compactionEnd(compaction.compacted, compaction.messages.size)
                if (compaction.compacted) {
                    state = state.copy(messages = compaction.messages)
                    budget.resetBaseline()
                }
                val changed = compaction.messages !== history
                history = compaction.messages
                if (!turnPrompt.current(currentContext)) continue
                if (changed) projection = projector.project(history, withContext(Dispatchers.IO) { promptProvider.requestMemory(currentContext) })
            }
            if (consumeUserInterrupt(currentContext.sessionId)) {
                actionQueue.clear()
                return state
            }
            val predictedInput = ContextTokenEstimator.calibrated(projection.breakdown.total, budget.baselineEstimate, budget.baselineUsage)
            emit(AgentEvent.ContextUsage(predictedInput, inputBudget, true, projection.breakdown))
            if (!turnPrompt.current(currentContext)) continue
            if (predictedInput >= inputBudget) {
                actionQueue.addLast(AgentAction.LlmError("", "input_budget_exceeded"))
                return state
            }
            return LlmAttempt(
                state, currentContext, currentTools, turnPrompt, providerInUse, ownedProviders,
                inputBudget, modelMetadata, budget, actionQueue, emit, telemetry,
                requestSystemPrompt, promptTools, compactionProvider, reuseMainPrefix, projector, projection,
                masked, predictedInput, beforeTrim, calibratedBeforeTrim
            ).run()
        }
    }

    // 每次回退重建一份流状态。挂起点只需保留本次调用对象，避免 D8 展开庞大的局部变量状态机。
    private inner class LlmAttempt(
        private var state: AgentSessionState,
        private val currentContext: AgentContext,
        private val currentTools: List<AgentTool>,
        private val turnPrompt: TurnPrompt,
        private val providerInUse: AIProvider,
        private val ownedProviders: MutableSet<AIProvider>,
        private val inputBudget: Int,
        private val modelMetadata: ModelMetadata,
        private val budget: LlmCallBudgetState,
        private val actionQueue: ArrayDeque<AgentAction>,
        private val emit: suspend (AgentEvent) -> Unit,
        private val telemetry: AgentTurnTelemetry,
        private val requestSystemPrompt: String,
        private val promptTools: List<AgentTool>,
        private val compactionProvider: AIProvider,
        private val reuseMainPrefix: Boolean,
        private val projector: RequestProjector,
        private val projection: RequestProjection,
        private val masked: Boolean,
        private val predictedInput: Int,
        private val beforeTrim: Int,
        private val calibratedBeforeTrim: Boolean
    ) {
        private val outboundMasker = sessionOutboundMaskers.getOrNull(currentContext.sessionId, masked)
        private val acc = LlmStreamBuffer(outboundMasker, reasoning = false)
        private val reasoningAcc = LlmStreamBuffer(outboundMasker, reasoning = true)
        private var samplingLoopCut = false
        private var userInterruptCut = false
        private val requestBreakdown = projection.breakdown
        private val requestEstimate = requestBreakdown.total
        private var finalResponse: AIResponse? = null
        private val responseMessageId = UUID.randomUUID().toString()
        private var assistantSnapshot: AgentEvent.AssistantText? = null
        private var snapshotSent = false
        private var persistedImages = emptyList<AgentImage>()

        private suspend fun captureSnapshot(): AgentEvent.AssistantText {
            assistantSnapshot?.let { return it }
            acc.finishText()
            reasoningAcc.finishText()
            val response = finalResponse ?: AIResponse(acc.toString(), reasoning = reasoningAcc.toString())
            val (images, attachments) = if (response.images.isNotEmpty()) generatedImagePersister.persist(response.images)
                else emptyList<AgentImage>() to emptyList<AgentAttachment>()
            persistedImages = images
            return AgentEvent.AssistantText(response.content, response.toolCalls,
                response.reasoning.orEmpty().ifEmpty { reasoningAcc.toString() }, response.signature.orEmpty(), response.inputTokens,
                response.outputTokens, response.messageCachedInputTokens(), response.thinkingBlocksJson.orEmpty(),
                attachments, responseMessageId, kotlinx.coroutines.CompletableDeferred()).also { assistantSnapshot = it }
        }
        private suspend fun publishSnapshot() {
            val snapshot = captureSnapshot()
            if (!snapshotSent) { emit(snapshot); snapshotSent = true }
            withTimeoutOrNull(PERSIST_WAIT_MS) { snapshot.persisted?.await() }
        }

        private val callStartElapsed = SystemClock.elapsedRealtime()
        private val callStartWall = System.currentTimeMillis()
        private var ttfbElapsed: Long? = null
        private var callError: String? = null
        private var callCompleted = false
        private var retryAttempts = 0
        private var callId = -1

        private suspend fun finishCall() {
            try {
                runCancellationSafeTail {
                    currentContext.sessionId?.let { sid ->
                        if (finalResponse != null || acc.isNotEmpty() || reasoningAcc.isNotEmpty()) runCatching {
                            val snapshot = captureSnapshot()
                            if (snapshot.hasSnapshotData() && !snapshot.persistenceConfirmed()) {
                                messagePersistenceUseCase.persist(sid, com.aharou.feature.agent.presentation.MessageRole.ASSISTANT,
                                    snapshot.content, id = responseMessageId, reasoning = snapshot.reasoning, toolCalls = snapshot.toolCalls,
                                    signature = snapshot.signature, thinkingBlocksJson = snapshot.thinkingBlocksJson,
                                    attachments = snapshot.attachments, inputTokens = snapshot.inputTokens,
                                    outputTokens = snapshot.outputTokens, cachedInputTokens = snapshot.cachedInputTokens)
                                snapshot.persisted?.complete(Unit)
                            }
                        }.onFailure { runCatching { FileLogger.w(TAG, "保存回复快照失败: " + it.javaClass.simpleName) } }
                    }
                    val durationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
                    val usage = finalResponse
                    runCatching {
                        llmCallRecordDao.insert(
                            LlmCallRecordEntity(
                                sessionId = currentContext.sessionId,
                                providerId = providerInUse.providerId.ifBlank { null },
                                model = providerInUse.model,
                                reasoningEffort = currentContext.reasoningEffort,
                                kind = "chat",
                                inputTokens = usage?.inputTokens ?: 0,
                                outputTokens = usage?.outputTokens ?: 0,
                                cachedInputTokens = usage?.cachedInputTokens ?: 0,
                                cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                                ttfbMillis = ttfbElapsed?.toInt(),
                                durationMillis = durationMillis,
                                status = when {
                                    callCompleted -> "success"
                                    callError != null -> "error"
                                    else -> "cancelled"
                                },
                                errorMessage = callError,
                                stopReason = usage?.stopReason,
                                retryCount = retryAttempts,
                                createdAt = callStartWall
                            )
                        )
                    }.onFailure { runCatching { FileLogger.w(TAG, "写入调用记录失败: " + it.javaClass.simpleName) } }
                }
            } catch (t: Throwable) {
                // 取消展开时不能再抛异常，否则 ART 可能直接终止进程。
                runCatching { FileLogger.w(TAG, "收尾落库异常: " + t.javaClass.simpleName) }
            }
        }

        suspend fun run(): AgentSessionState = try {
            collectStream()
            completeResponse()
            state
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recoverFailure(e)
        } finally {
            finishCall()
        }

        private suspend fun collectStream() {
            val messagesToSend = outboundMasker?.let { projection.messages.maskedForOutbound(it) } ?: projection.messages
            callId = telemetry.llmRequest(providerInUse.providerId, providerInUse.model, messagesToSend.size,
                promptTools.size, predictedInput, beforeTrim, requestEstimate, calibratedBeforeTrim)
            if (providerInUse is AnthropicAdapter) {
                // 部分 Messages 端点会在生成前校验「输入 + max_tokens」总和不超上下文窗口，
                // 输入越接近上限越容易 400；按本次剩余窗口收窄输出上限，每次请求重算。
                val contextWindow = modelMetadata.contextTokens.takeIf { it > 0 } ?: ModelContextPolicy.DEFAULT_CONTEXT_TOKENS
                val remaining = (contextWindow - predictedInput).coerceAtLeast(1)
                providerInUse.maxOutputTokens = minOf(ModelContextPolicy.outputReserveTokens(modelMetadata), remaining)
            }
            promptProvider.recordMemoryInjection(currentContext, projection.injectedNames)
            providerInUse.completeStream(requestSystemPrompt, messagesToSend, promptTools, currentContext.reasoningEffort, fastMode = currentContext.fastMode)
                .takeWhile {
                    userInterruptCut = consumeUserInterrupt(currentContext.sessionId)
                    !samplingLoopCut && !userInterruptCut
                }.collect { processChunk(it) }
            acc.finishText()
            reasoningAcc.finishText()
            acc.flushPending(emit)
            reasoningAcc.flushPending(emit)
        }

        private fun resetDeltas() {
            acc.reset()
            reasoningAcc.reset()
        }

        private fun firstByte() {
            if (ttfbElapsed != null) return
            ttfbElapsed = SystemClock.elapsedRealtime() - callStartElapsed
            telemetry.llmFirstByte(callId)
        }

        private suspend fun processChunk(chunk: AIStreamChunk) {
            when (chunk) {
                is AIStreamChunk.RequestQueued -> emit(AgentEvent.RequestQueued(chunk.requestsAhead))
                AIStreamChunk.RequestStarted -> emit(AgentEvent.RequestStarted)
                is AIStreamChunk.TextDelta -> {
                    firstByte()
                    samplingLoopCut = acc.append(chunk.text, emit)
                }
                is AIStreamChunk.ReasoningDelta -> {
                    firstByte()
                    samplingLoopCut = reasoningAcc.append(chunk.text, emit)
                }
                is AIStreamChunk.Retrying -> {
                    retryAttempts = maxOf(retryAttempts, chunk.attempt)
                    resetDeltas()
                    emit(AgentEvent.Retrying(chunk.attempt, chunk.maxRetries, chunk.error))
                }
                is AIStreamChunk.KeySwitched -> {
                    resetDeltas()
                    emit(AgentEvent.KeySwitched(chunk.newIndex, chunk.total))
                }
                is AIStreamChunk.Final -> {
                    firstByte()
                    finalResponse = outboundMasker?.let { chunk.response.restoredFromOutbound(it) } ?: chunk.response
                }
                is AIStreamChunk.ToolCallDeclared -> {
                    firstByte()
                    emit(AgentEvent.ToolCallPreparing(chunk.name))
                }
                is AIStreamChunk.ToolCallArgumentProgress -> emit(toolCallProgressEvent(chunk))
            }
        }

        private suspend fun completeResponse() {
            val aiResponse = finalResponse ?: AIResponse(content = acc.toString())
            val snapshot = captureSnapshot()
            telemetry.llmStreamEnd(callId, acc.length, reasoningAcc.length, snapshot.toolCalls.size, aiResponse.stopReason, aiResponse.inputTokens, aiResponse.outputTokens, retryAttempts, aiResponse.cachedInputTokens, aiResponse.cacheCreationTokens)
            callCompleted = true
            if (userInterruptCut) actionQueue.clear()
            if (!userInterruptCut && aiResponse.stopReason == "model_context_window_exceeded" && recoverOverflow()) return
            if (!userInterruptCut) {
                budget.record(projector, projection, aiResponse.inputTokens, responseMessageId,
                    !masked && aiResponse.toolCalls.isEmpty() && !aiResponse.isAborted && !aiResponse.isTruncated)
                emit(AgentEvent.ContextUsage(
                    if (budget.baselineUsage > 0) budget.baselineUsage else requestEstimate, inputBudget, budget.baselineUsage <= 0,
                    requestBreakdown
                ))
            }
            if (snapshot.hasSnapshotData()) publishSnapshot()
            if (!userInterruptCut) {
                val response = aiResponse.copy(reasoning = snapshot.reasoning, images = persistedImages.ifEmpty { aiResponse.images })
                actionQueue.addLast(AgentAction.LlmResponse(response, messageId = responseMessageId))
            }
        }

        private suspend fun recoverOverflow(): Boolean {
            if (budget.overflowRecoveryAttempted) return false
            budget.overflowRecoveryAttempted = true
            val reuse = reuseMainPrefix && turnPrompt.current(currentContext)
            val recovery = contextCompactor.compactIfNeeded(state.messages, compactionProvider,
                currentContext.sessionId, overflowRecovery = true, windowProvider = providerInUse,
                systemPrompt = if (reuse) requestSystemPrompt else "", tools = if (reuse) promptTools else emptyList(), currentInputTokens = predictedInput) { emit(it) }
            if (!recovery.compacted) return false
            state = state.copy(messages = recovery.messages)
            budget.resetBaseline()
            actionQueue.addLast(AgentAction.InitRequest(recovery.messages))
            return true
        }

        private suspend fun recoverFailure(e: Exception): AgentSessionState {
            tryRecoverThinkingSignature(e, state, currentContext.sessionId, messagePersistenceUseCase)?.let {
                actionQueue.addLast(AgentAction.InitRequest(it.messages))
                return it
            }
            // provider 级失败且本轮未吐出内容：切回退供应商重发（放在溢出恢复之前，压缩救不回来这类错）
            val overflow = isContextOverflow(e)
            if (!overflow && finalResponse == null && acc.isEmpty() && reasoningAcc.isEmpty() && (e.isKeySwitchFailure() || e.isQuotaExhausted())) {
                if (failoverCoordinator.isActive(currentContext.sessionId)) {
                    // 备用也撑不住：撤销覆盖回到主供应商，并把「备用为什么没接上」随事件交给 UI。
                    failoverCoordinator.deactivate(currentContext.sessionId)
                    emit(revertedFallbackEvent(currentContext.sessionId, providerInUse, e, aiProviderRepository, sessionUseCase, defaultModelSettingsRepository))
                } else {
                    val origin = aiProviderRepository.getProviderById(providerInUse.providerId)
                    val target = origin?.let { failoverCoordinator.activate(currentContext.sessionId, it) }
                    if (target != null) {
                        emit(switchedFallbackEvent(origin, target, e))
                        val fb = createStandaloneProvider(target, currentContext.sessionId).also { ownedProviders.add(it) }
                        return executeLlmEffect(state, currentContext, currentTools, turnPrompt, fb,
                            ownedProviders, inputBudget, modelMetadata, budget, actionQueue, emit, telemetry)
                    }
                }
            }
            if (overflow && finalResponse == null && acc.isEmpty() && reasoningAcc.isEmpty() && recoverOverflow()) {
                callError = e.message
                return state
            }
            callError = e.message ?: e.javaClass.simpleName
            telemetry.llmStreamFailed(callId, callError ?: "unknown", acc.length)
            if (finalResponse != null || acc.isNotEmpty() || reasoningAcc.isNotEmpty()) {
                if (captureSnapshot().hasSnapshotData()) publishSnapshot()
            }
            // 多 Key 的自动切换与重发已在 adapter 内完成（见 AIProvider.keySwitcher）；
            // 走到这里说明不是 Key 问题、或候选 Key 已全部失败；证书类失败再补一句可操作提示。
            val errorText = "LLM 调用失败: ${e.message}" + (com.aharou.core.net.TlsFailure.detailOrNull(e)?.let { "（$it）" } ?: "")
            actionQueue.addLast(AgentAction.LlmError(errorText))
            return state
        }
    }

    /**
     * 一次回合的多个工具调用合并为「一个提案批量审批」：先逐条纯评估（策略引擎 + planMode 特例），
     * 放行的直接进批准集、策略拒绝的记为拒绝结果、需询问的合并成一个批次一次性挂起等用户决定；
     * 用户拒绝（含「全部拒绝」）则整批取消。结果作为 [AgentAction.PermissionBatchEvaluated] 回灌主循环。
     */
    private suspend fun handlePermissionBatchEffect(
        toolCalls: List<ToolCall>,
        currentContext: AgentContext,
        toolsByName: Map<String, AgentTool>,
        actionQueue: ArrayDeque<AgentAction>,
        emit: suspend (AgentEvent) -> Unit
    ) {
        val gate = PermissionGate(policyEngine, permissionManager, fileAccess, receiptRepository) {
            remoteDeviceSettings.current().enabled
        }
        val approved = mutableListOf<ToolCall>()
        val rejectedResults = mutableMapOf<String, ToolBatchResult>()
        val asks = mutableListOf<Pair<ToolCall, PermissionVerdict.Ask>>()
        val argsPreviews = toolCalls.associate { it.id to JsonObject(it.arguments).toString().take(500) }
        // 参数预检先于权限评估：缺必填参数的调用不弹授权、不执行，直接回一条模型能读懂的错误。
        rejectedResults.putAll(ToolArgumentPrecheck.rejectInvalid(toolCalls, toolsByName, argsPreviews, emit) { call, problem ->
            toolError(call, problem, ToolArgumentPrecheck.ERROR_CODE)
        })
        toolCalls.forEach { toolCall ->
            val argsPreview = argsPreviews.getValue(toolCall.id)
            if (toolCall.id in rejectedResults) return@forEach
            val tool = toolsByName[toolCall.name]
            val vaultDenied = tool != null && !tool.acceptsSecrets && vault.hasPlaceholders(toolCall.arguments)
            val verdict = if (tool == null) {
                // 不在允许清单里的调用：不问权限、也不执行，直接回一条错误结果。
                PermissionVerdict.Deny("工具「${toolCall.name}」在当前会话不可用（不在允许的工具清单内）。", TOOL_NOT_ALLOWED_CODE)
            } else if (vaultDenied) {
                // 含密钥占位符但工具未 opt-in：绝不拿字面量去跑，直接拒绝并说明。
                PermissionVerdict.Deny("工具「${toolCall.name}」的参数含密钥占位符，但该工具不接受密钥：密钥只供给配置了它的连接器，绝不给命令或脚本。请改用配置了该密钥的连接器。", "VAULT_PLACEHOLDER_REJECTED")
            } else {
                gate.evaluate(tool, toolCall.id, toolCall.arguments, argsPreview, currentContext.mode,
                    currentContext.sessionId, currentContext.projectRoot, currentContext)
            }
            when (verdict) {
                PermissionVerdict.Allow -> approved.add(toolCall)
                is PermissionVerdict.Deny -> {
                    val result = toolError(toolCall, verdict.reason, verdict.code)
                    emit(AgentEvent.ToolCallFinished(toolCall.id, toolCall.name, result, true, argsPreview))
                    rejectedResults[toolCall.id] = ToolBatchResult(toolCall.id, toolCall.name, result, true)
                }
                is PermissionVerdict.Ask -> {
                    asks.add(toolCall to verdict)
                    approved.add(toolCall)
                }
            }
        }

        // 需询问的项一次性挂起一个批次，等用户对整批做决定。
        val userRejected = if (asks.isNotEmpty()) {
            val batch = PendingPermissionBatch(
                id = UUID.randomUUID().toString(),
                sessionId = currentContext.sessionId.orEmpty(),
                items = asks.map { it.second.request }
            )
            val decisions = gate.awaitBatch(batch, asks.map { it.second }, currentContext.projectRoot)
            asks.any { decisions[it.first.id] == PermissionChoice.REJECT }
        } else false

        if (userRejected) {
            // 用户拒绝本批：整批取消，已先行被策略拒绝的项其真实原因随 rejectedResults 保留。
            actionQueue.addLast(AgentAction.PermissionBatchEvaluated(emptyList(), rejectedResults, userRejected = true))
            return
        }
        approved.forEach { emit(AgentEvent.ToolCallStarted(it.id, it.name, argsPreviews.getValue(it.id))) }
        actionQueue.addLast(AgentAction.PermissionBatchEvaluated(approved, rejectedResults))
    }

    /**
     * 并行执行一批已批准的工具，再串行收口 mode 切换、通知注入与完成事件。
     * 抽成独立函数的目的是控制协程状态机体积（见 [runAgentLoop] 注释）。
     *
     * @return 可能被模式切换等改写的新上下文。
     */
    private suspend fun executeToolBatchEffect(
        toolCalls: List<ToolCall>,
        initialContext: AgentContext,
        toolsByName: Map<String, AgentTool>,
        actionQueue: ArrayDeque<AgentAction>,
        emit: suspend (AgentEvent) -> Unit,
        telemetry: AgentTurnTelemetry
    ): AgentContext {
        val batchId = telemetry.toolBatchStart(toolCalls)
        var currentContext = initialContext
        // 并行执行本批已批准的工具。先统一记录 checkpoint（editFile/writeFile 修改前快照），
        // 再并行执行；mode 切换检查在结果收集后于主协程串行处理（planApproval 单例）。
        toolCalls.forEach { toolCall ->
            if (toolCall.name == "editFile" || toolCall.name == "writeFile") {
                (toolCall.arguments["path"] as? JsonPrimitive)?.contentOrNull?.let { path ->
                    currentContext.sessionId?.let { sid ->
                        checkpointManager.beforeFileModified(sid, path)
                    }
                }
            }
        }

        // 批内去重：同一次响应里的同名同参调用只执行第一次，重复项不执行、只补一条说明；
        // 仍按原顺序返回（tool 消息条数须与 assistant(toolCalls) 对齐，否则 API 报 400）。
        val seenSignatures = HashSet<String>()
        val duplicateCall = BooleanArray(toolCalls.size)
        toolCalls.forEachIndexed { index, toolCall ->
            if (!seenSignatures.add(toolCallSignature(toolCall))) duplicateCall[index] = true
        }

        val normalizePath: (String) -> String? =
            runCatching { fileAccess.forWorkspace(initialContext.projectRoot)::toDisplayPath }.getOrNull() ?: { _: String -> null }
        // 仅对写类工具按归一化路径互斥加锁，同文件并发只读（readFile/diagnostics/git_blame）不误串行。
        val pathLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
        val ordering = BatchToolOrder.plan(toolCalls, normalizePath)
        val runResults = if (toolCalls.isEmpty()) {
            emptyList()
        } else {
            coroutineScope {
                toolCalls.mapIndexed { index, toolCall ->
                    val isDuplicate = duplicateCall[index]
                    async {
                        ordering.awaitWrites(index)
                        ordering.trackWrite(index) {
                            if (isDuplicate) {
                                ToolRunResult(
                                    toolError(toolCall, "与本次响应中前面同名的调用参数完全相同，已跳过重复执行。", "DUPLICATE_TOOL_CALL"),
                                    true
                                )
                            } else {
                                val tool = toolsByName[toolCall.name]
                                val execute: suspend () -> ToolRunResult = { when {
                                    tool == null -> ToolRunResult(toolError(toolCall, "工具「${toolCall.name}」在当前会话不可用（不在允许的工具清单内）。", TOOL_NOT_ALLOWED_CODE), true)
                                    tool is StreamingAgentTool -> runToolStream(tool, toolCall, currentContext) { emit(it) }
                                    else -> runToolSync(tool, toolCall, currentContext)
                                } }
                                val isWriteCall = toolCall.name == "editFile" || toolCall.name == "writeFile"
                                val lock = if (isWriteCall) {
                                    (toolCall.arguments["path"] as? JsonPrimitive)?.contentOrNull
                                        ?.let { raw -> normalizePath(raw) ?: raw }
                                        ?.let { key -> pathLocks.computeIfAbsent(key) { Mutex() } }
                                } else null
                                runIdempotentToolCall(idempotencyStore, currentContext.sessionId, toolCall,
                                    computeSignature = { toolCallSignature(toolCall) },
                                    conflict = { ToolRunResult(toolError(toolCall, "同一工具调用 id 的参数与上次不同，已拒绝重跑。", TOOL_CALL_ARGUMENT_MISMATCH_CODE), true) }
                                ) { if (lock == null) execute() else lock.withLock { execute() } }
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // 串行处理 mode 切换并组装批量结果。
        val batchResults = mutableListOf<ToolBatchResult>()
        toolCalls.forEachIndexed { index, toolCall ->
            val runResult = runResults.getOrNull(index)
                ?: ToolRunResult(toolError(toolCall, "工具未执行", "TOOL_NOT_EXECUTED"), true)
            verificationHook.recordToolResult(currentContext.sessionId, toolCall, runResult.raw)
            var rawResult = runResult.raw
            var isError = runResult.isError
            // 写入成功后记录内容摘要，供回退时判断文件是否被检查点之外的操作改过
            if (!isError && (toolCall.name == "editFile" || toolCall.name == "writeFile")) {
                (toolCall.arguments["path"] as? JsonPrimitive)?.contentOrNull?.let { path ->
                    currentContext.sessionId?.let { sid -> checkpointManager.afterFileModified(sid, path) }
                }
            }
            val (newCtx, updated) = checkPlanModeTransition(toolCall, isError, currentContext)
            if (updated) {
                val reason = (toolCall.arguments["reason"] as? JsonPrimitive)?.content?.trim()
                    ?: toolCall.arguments["reason"]?.toString()?.replace("\"", "")?.trim()
                    ?: ""
                emit(AgentEvent.ModeChanged(newCtx.mode, reason))

                if (currentContext.mode == AgentMode.PLAN && newCtx.mode != AgentMode.PLAN) {
                    val choice = planApprovalManager.awaitApproval(reason, currentContext.sessionId)
                    if (choice == PlanApprovalChoice.APPROVE) {
                        currentContext = newCtx
                        rawResult += formatModeSwitchNotice(newCtx.mode, promptProvider, MODE_REMINDER_PLAN_FILE, LEADING_COMMENT)
                    } else {
                        currentContext = currentContext.copy(mode = AgentMode.PLAN)
                        rawResult = toolError(toolCall, "用户希望补充说明或调整方案，当前保持在 PLAN 模式。请等待用户输入具体的补充或修改意见，不要自行臆测修改，待用户明确反馈后再继续。", "MODE_SWITCH_REJECTED")
                        isError = true
                    }
                } else {
                    currentContext = newCtx
                    rawResult += formatModeSwitchNotice(newCtx.mode, promptProvider, MODE_REMINDER_PLAN_FILE, LEADING_COMMENT)
                }
            }
            batchResults.add(ToolBatchResult(toolCall.id, toolCall.name, rawResult, isError, runResult.attachments, runResult.images))
        }

        // 本轮内到达的后台任务/子代理完成通知：搭在本批最后一条工具结果上立即送达，
        // AI 当轮即可感知，不必等本轮结束再起新一轮。ack 放到完成事件发出（结果已落库）之后：
        // 中途被取消时通知仍留在队列里，由后续批次或本轮结束的兜底路径送达。
        val notifySessionId = currentContext.sessionId
        val notifications = if (notifySessionId != null && batchResults.isNotEmpty()) {
            // 用户打断是给循环看的开关，不是要给模型读的提示，别当通知注入进去。
            agentNotificationCenter.peek(notifySessionId)
                .filter { it.kind != AgentNotificationKind.USER_INTERRUPT }
        } else {
            emptyList()
        }
        if (notifications.isNotEmpty()) {
            val modeChange = notifications.lastOrNull { it.kind == AgentNotificationKind.MODE_CHANGE }
            val newMode = modeChange?.newMode
            if (newMode != null) {
                // 用户在工作期间切换模式：本轮后续批次的权限判定立即改用新模式。
                // 与 SessionUseCase.updateMode 保持同一套语义：进入 PLAN 记下进入前的模式，其余情况清空。
                val prevMode = currentContext.mode
                currentContext = if (newMode == AgentMode.PLAN) {
                    currentContext.copy(
                        mode = AgentMode.PLAN,
                        modeBeforePlan = if (prevMode != AgentMode.PLAN) prevMode else currentContext.modeBeforePlan
                    )
                } else {
                    currentContext.copy(mode = newMode, modeBeforePlan = null)
                }
            }
            val last = batchResults.last()
            var injected = eventInjector.inject(last.result, notifications)
            if (newMode != null) {
                injected += formatModeSwitchNotice(newMode, promptProvider, MODE_REMINDER_PLAN_FILE, LEADING_COMMENT, external = true)
            }
            batchResults[batchResults.lastIndex] = last.copy(result = injected)
        }

        // 按原顺序推送完成事件，然后并发等待所有持久化完成信号，避免 N 条结果串行等落库。
        val persistWaiters = batchResults.map { br ->
            val persisted = kotlinx.coroutines.CompletableDeferred<Unit>()
            emit(AgentEvent.ToolCallFinished(br.id, br.toolName, br.result, br.isError,
                attachments = br.attachments, persisted = persisted))
            persisted
        }
        if (persistWaiters.isNotEmpty()) {
            withTimeoutOrNull(PERSIST_WAIT_MS) { persistWaiters.awaitAll() }
        }
        if (notifySessionId != null && notifications.isNotEmpty()) {
            agentNotificationCenter.ack(notifySessionId, notifications.map { it.seq })
        }
        telemetry.toolBatchEnd(batchId, batchResults.size, batchResults.count { it.isError })
        actionQueue.addLast(AgentAction.ToolBatchFinished(batchResults))
        return currentContext
    }

    /** 工具调用的去重签名：去掉人话标题后按工具名与规范参数比对，防止仅改 tool_title 绕过去重。 */
    private fun toolCallSignature(toolCall: ToolCall): String =
        toolCall.name + "\u0000" + JsonObject(com.aharou.feature.agent.domain.tool.stripToolTitle(toolCall.arguments)).toString()

    private fun toolError(call: ToolCall, message: String, code: String): String = try {
        toolOutputStore.process(call.name, call.id, ToolResult.Error(message, code).redactWith(vault)).toTransportString()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ToolResult.Error("Tool output processing failed", "TOOL_OUTPUT_PROCESSING_FAILED").toTransportString()
    }

    private suspend fun runToolSync(tool: AgentTool?, toolCall: ToolCall, context: AgentContext): ToolRunResult {
        val name = toolCall.name
        if (tool == null) {
            return ToolRunResult(toolError(toolCall, "工具 $name 不存在", "TOOL_NOT_FOUND"), true)
        }
        return try {
            withContext(Dispatchers.IO) {
                val result = tool.executeWithContext(vault.execArgs(tool.acceptsSecrets, toolCall.arguments), context)
                val attachments = if (name == "sendFile" || name == "generateImage") extractFileAttachments(result) else emptyList()
                val images = if (result is ToolResult.Success) result.images else emptyList()
                val transportResult = if (attachments.isNotEmpty()) stripLocalPathFromAttachments(result) else result
                val processed = toolOutputStore.process(name, toolCall.id, transportResult.redactWith(vault))
                ToolRunResult(reminderEngine.decorate(name, toolCall.arguments, processed, context.projectRoot), processed is ToolResult.Error, attachments, images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolRunResult(toolError(toolCall, "工具执行失败: ${e.message}", "TOOL_EXECUTION_FAILED"), true)
        }
    }

    private suspend fun activeModelSupportsVision(sessionId: String?): Boolean {
        val config = resolveProviderConfig(sessionId) ?: return false
        val metadata = modelMetadataService.resolve(config.id, config.type, config.effectiveModel)
        return metadata.supportsVision
    }

    private suspend fun resolveCompactionFallbackProvider(sessionId: String? = null): AIProvider? {
        val providerId = compactionModelSettingsRepository.getCompactionProviderId().trim()
        if (providerId.isEmpty()) return null
        val model = compactionModelSettingsRepository.getCompactionModel().trim()
        if (model.isEmpty()) return null
        val config = aiProviderRepository.getProviderById(providerId) ?: return null
        if (!config.isEnabled || !config.hasUsableApiKey) return null
        return createStandaloneProvider(config.copy(selectedModel = model), sessionId)
    }

    private suspend fun resolveTitleFallbackProvider(sessionId: String?): AIProvider? {
        val providerId = titleModelSettingsRepository.getTitleProviderId().trim()
        if (providerId.isEmpty()) return null
        val model = titleModelSettingsRepository.getTitleModel().trim()
        if (model.isEmpty()) return null
        val config = aiProviderRepository.getProviderById(providerId) ?: return null
        if (!config.isEnabled || !config.hasUsableApiKey) return null
        return createStandaloneProvider(config.copy(selectedModel = model), sessionId)
    }

    override suspend fun generateTitle(sessionId: String, request: String): String? = runCatching {
        val provider = resolveTitleFallbackProvider(sessionId) ?: getEffectiveProvider(sessionId)
        val prompt = promptProvider.resolvePrompt(TITLE_GENERATOR_FILE).replace(LEADING_COMMENT, "")
        val callStartWall = System.currentTimeMillis()
        val callStartElapsed = SystemClock.elapsedRealtime()
        var callCompleted = false
        var callError: String? = null
        var usage: AIResponse? = null
        val response = try {
            val masker = outboundMaskerOrNull(generalSettingsRepository.privacyMaskingEnabled())
            val resp = provider.complete(
                systemPrompt = prompt,
                messages = listOf(AgentMessage.UserMessage(content = request.maskIfNeeded(masker))),
                tools = emptyList()
            ).let { if (masker == null) it else it.restoredFromOutbound(masker) }
            usage = resp
            callCompleted = true
            resp
        } catch (e: CancellationException) {
            callError = "cancelled"
            throw e
        } catch (e: Exception) {
            callError = e.message ?: e.javaClass.simpleName
            throw e
        } finally {
            val durationMillis = (SystemClock.elapsedRealtime() - callStartElapsed).toInt()
            runCatching {
                llmCallRecordDao.insert(
                    LlmCallRecordEntity(
                        sessionId = sessionId,
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        kind = "title",
                        inputTokens = usage?.inputTokens ?: 0,
                        outputTokens = usage?.outputTokens ?: 0,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        ttfbMillis = null,
                        durationMillis = durationMillis,
                        status = if (callCompleted) "success" else "error",
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        createdAt = callStartWall
                    )
                )
            }
            closeProvidersSafely(listOf(provider))
        }
        response.content.trim().take(TITLE_MAX_CHARS).ifBlank { null }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成会话标题失败", e)
    }.getOrNull()

    override suspend fun completeOnce(
        systemPrompt: String,
        userText: String,
        sessionId: String?
    ): String? = runCatching {
        val provider = getEffectiveProvider(sessionId)
        try {
            val masker = outboundMaskerOrNull(generalSettingsRepository.privacyMaskingEnabled())
            provider.complete(
                systemPrompt = systemPrompt,
                messages = listOf(AgentMessage.UserMessage(content = userText.maskIfNeeded(masker))),
                tools = emptyList()
            ).content.restoreIfNeeded(masker).trim().ifBlank { null }
        } finally {
            closeProvidersSafely(listOf(provider))
        }
    }.onFailure { e ->
        FileLogger.w(TAG, "一次性调用失败", e)
    }.getOrNull()

    override suspend fun completeOnceWithImage(systemPrompt: String, userText: String, images: List<AgentImage>, sessionId: String?) =
        runOneShotWithImage(systemPrompt, userText, images) { getEffectiveProvider(sessionId) to outboundMaskerOrNull(generalSettingsRepository.privacyMaskingEnabled()) }

    override suspend fun generateCommitMessage(diff: String): String? = runCatching {
        if (diff.isBlank()) return@runCatching null
        val provider = getEffectiveProvider(sessionId = null)
        try {
            val prompt = promptProvider.resolvePrompt(COMMIT_GENERATOR_FILE).replace(LEADING_COMMENT, "")
            val truncatedDiff = diff.take(12000)
            val masker = outboundMaskerOrNull(generalSettingsRepository.privacyMaskingEnabled())
            val resp = provider.complete(
                systemPrompt = prompt,
                messages = listOf(AgentMessage.UserMessage(content = "git diff:\n```diff\n${truncatedDiff.maskIfNeeded(masker)}\n```")),
                tools = emptyList()
            )
            val line = resp.content.restoreIfNeeded(masker).lines().firstOrNull { it.isNotBlank() }?.trim()
                ?.removeSurrounding("`")
                ?.removePrefix("\"")
                ?.removeSuffix("\"")
                ?.trim()
            line?.take(100)?.ifBlank { null }
        } finally {
            closeProvidersSafely(listOf(provider))
        }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成提交信息失败", e)
    }.getOrNull()

    override suspend fun curateMemory(sessionId: String, projectRoot: String?, transcript: String): Int {
        if (transcript.isBlank() || promptProvider.memoryMode(sessionId) != SessionMemoryMode.NORMAL) return 0
        var provider: AIProvider? = null
        return try {
            val resolved = resolveCompactionFallbackProvider(sessionId) ?: getEffectiveProvider(sessionId)
            provider = resolved
            val saved = memoryCurator.curate(resolved, sessionId, projectRoot, transcript, outboundMaskerOrNull(generalSettingsRepository.privacyMaskingEnabled()))
            if (saved > 0) promptProvider.invalidateMemoryCache(sessionId, projectRoot)
            if (promptProvider.memoryMode(sessionId) == SessionMemoryMode.NORMAL) memoryCompactor.get().compactIfDue(projectRoot, MemoryScope.PROJECT)
            saved
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            FileLogger.w(TAG, "记忆兑现失败: ${e.message}", e)
            0
        } finally {
            provider?.let { closeProvidersSafely(listOf(it)) }
        }
    }

    private suspend fun runToolStream(
        tool: AgentTool, 
        toolCall: ToolCall,
        context: AgentContext,
        onEvent: suspend (AgentEvent) -> Unit
    ): ToolRunResult {
        return try {
            withContext(Dispatchers.IO) {
                val live = StringBuilder()
                var lastEmitMs = 0L
                var finalResult: ToolResult? = null
                (tool as StreamingAgentTool).executeStream(vault.execArgs(tool.acceptsSecrets, toolCall.arguments), context).collect { ev ->
                    when (ev) {
                        is ToolStreamEvent.Progress -> {
                            live.append(ev.chunk).append('\n')
                            if (live.length > LIVE_TAIL_CHARS) {
                                live.delete(0, live.length - LIVE_TAIL_CHARS)
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                                lastEmitMs = now
                                onEvent(AgentEvent.ToolCallProgress(toolCall.id, toolCall.name, live.toString()))
                            }
                        }
                        is ToolStreamEvent.Completed -> finalResult = ev.result
                    }
                }
                val result = finalResult ?: ToolResult.Error("流式工具未返回结果", "MISSING_STREAM_RESULT")
                val processed = toolOutputStore.process(toolCall.name, toolCall.id, result.redactWith(vault))
                val images = if (result is ToolResult.Success) result.images else emptyList()
                ToolRunResult(reminderEngine.decorate(toolCall.name, toolCall.arguments, processed, context.projectRoot), processed is ToolResult.Error, images = images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolRunResult(toolError(toolCall, "工具执行失败: ${e.message}", "TOOL_EXECUTION_FAILED"), true)
        }
    }

    private fun takeModeReminderIfChanged(sessionId: String?, mode: AgentMode): String? {
        if (sessionId == null) return formatModeReminder(mode, promptProvider, MODE_REMINDER_PLAN_FILE, MODE_REMINDER_AUTO_FILE, LEADING_COMMENT)
        if (lastInjectedMode[sessionId] == mode) return null
        lastInjectedMode[sessionId] = mode
        return formatModeReminder(mode, promptProvider, MODE_REMINDER_PLAN_FILE, MODE_REMINDER_AUTO_FILE, LEADING_COMMENT)
    }
}
