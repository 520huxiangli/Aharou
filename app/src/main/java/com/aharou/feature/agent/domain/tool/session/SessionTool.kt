package com.aharou.feature.agent.domain.tool.session

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.tool.AbstractContextualTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 会话浏览工具（`sessions`）：让 AI 看到**当前工作区**下的其他会话——列出、搜索、读取。
 *
 * 访问范围严格锁在当前会话所属的工作区：所有查询都按该工作区的 `workspacePath` 过滤，读取单个会话时
 * 再校验其归属，跨工作区一律拒绝。工作区之间是有意隔离的（不同于 `task` 那条按父子关系走的口子）。
 */
class SessionTool @Inject constructor(
    private val sessionUseCase: SessionUseCase,
    private val chatSessionDao: ChatSessionDao,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val aiProviderRepository: AIProviderRepository,
) : AbstractContextualTool() {

    private companion object {
        const val TAG = "SessionTool"

        const val DEFAULT_LIST_LIMIT = 30
        const val DEFAULT_READ_LIMIT = 40
        const val MAX_LIMIT = 200

        /** 单条消息回填给模型的最大字符数；太长只截断，避免一次读爆上下文。 */
        const val READ_CONTENT_MAX = 2_000
    }

    override val name = "sessions"

    override val description =
        "查看或调整当前工作区下的会话。action=list 列出本工作区会话；search 在本工作区聊天记录里搜关键词；" +
            "read 读某个会话的消息（传 session_id，取自 list）；" +
            "set_model 切换指定或当前会话绑定的供应商与模型；set_reasoning_effort 切换指定或当前会话的思考强度。" +
            "只能访问当前工作区的会话——其它工作区是有意隔离的，一律看不到。"

    // 读动作走 READ_AGENT_CONFIG 自动放行；写会话状态动作走 MODIFY_SESSION_STATE。
    override val capabilities = setOf(ToolCapability.READ_AGENT_CONFIG)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when ((args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
            "set_model", "set_reasoning_effort" -> setOf(ToolCapability.MODIFY_SESSION_STATE)
            else -> capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            "action", ParameterType.STRING,
            "操作：list 列出当前工作区会话 / search 在当前工作区聊天记录里搜关键词 / read 读某个会话的消息 / set_model 切换会话模型 / set_reasoning_effort 切换思考强度",
            true,
            enum = listOf("list", "search", "read", "set_model", "set_reasoning_effort"),
        ),
        "session_id" to ToolParameter(
            "session_id", ParameterType.STRING,
            "目标会话 id（read 必填；set_model / set_reasoning_effort 可选，省略时作用于当前会话）", false,
        ),
        "provider_id" to ToolParameter(
            "provider_id", ParameterType.STRING,
            "set_model 可选：目标供应商 id；省略时沿用该会话或默认供应商", false,
        ),
        "model" to ToolParameter(
            "model", ParameterType.STRING,
            "set_model 必填：目标模型名（须存在于对应供应商的模型列表中）", false,
        ),
        "reasoning_effort" to ToolParameter(
            "reasoning_effort", ParameterType.STRING,
            "set_reasoning_effort 必填：思考强度（none / default / low / medium / high / xhigh / max）", false,
            enum = listOf("none", "default", "low", "medium", "high", "xhigh", "max"),
        ),
        "query" to ToolParameter(
            "query", ParameterType.STRING,
            "search 专用：关键词", false,
        ),
        "limit" to ToolParameter(
            "limit", ParameterType.INTEGER,
            "可选：返回条数上限（list/search 默认 $DEFAULT_LIST_LIMIT，read 默认 $DEFAULT_READ_LIMIT）", false,
        ),
    )

    override suspend fun executeWithContext(args: Map<String, JsonElement>, context: AgentContext): ToolResult {
        val workspace = resolveWorkspace(context)
            ?: return ToolResult.Error("拿不到当前会话的工作区，无法浏览会话", "NO_WORKSPACE")
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: "list"
        val limit = (args["limit"] as? JsonPrimitive)?.intOrNull
        return try {
            when (action) {
                "list" -> listSessions(workspace, limit)
                "search" -> searchMessages(workspace, args, limit)
                "read" -> readSession(workspace, args, limit)
                "set_model" -> setSessionModel(workspace, context, args)
                "set_reasoning_effort" -> setSessionReasoningEffort(workspace, context, args)
                else -> ToolResult.Error("未知 action：$action（支持 list / search / read / set_model / set_reasoning_effort）", "INVALID_ARGS")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "sessions 执行失败：$action", e)
            ToolResult.Error("会话操作失败：${e.message}", "SESSION_QUERY_FAILED")
        }
    }

    /** 解析当前工作区：优先取当前会话的 workspacePath，退回上下文里的 projectRoot。 */
    private suspend fun resolveWorkspace(context: AgentContext): String? {
        val fromSession = context.sessionId?.let { sessionUseCase.getSessionById(it)?.workspacePath }
        return fromSession?.takeIf { it.isNotBlank() }
            ?: context.projectRoot.takeIf { it.isNotBlank() }
    }

    /** 列出当前工作区的根会话。 */
    private suspend fun listSessions(workspace: String, limit: Int?): ToolResult {
        val sessions = chatSessionDao.getRootSessionsByWorkspaceOnce(workspace)
            .take((limit ?: DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIMIT))
        return ToolResult.Success(
            buildJsonObject {
                put("workspace", workspace)
                put("count", sessions.size)
                put("sessions", buildJsonArray {
                    sessions.forEach { s ->
                        addJsonObject {
                            put("id", s.id)
                            put("title", s.title)
                            put("updatedAt", s.updatedAt)
                            put("providerId", s.providerId ?: "")
                            put("model", s.model ?: "")
                        }
                    }
                })
            }
        )
    }

    /** 在当前工作区的聊天记录里按关键词搜索（跨会话，命中用户 / 助手正文）。 */
    private suspend fun searchMessages(workspace: String, args: Map<String, JsonElement>, limit: Int?): ToolResult {
        val query = (args["query"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (query.isNullOrBlank()) return ToolResult.Error("search 需要 query", "MISSING_ARGS")
        val hits = messagePersistenceUseCase.searchInWorkspace(
            workspace, query, (limit ?: DEFAULT_LIST_LIMIT).coerceIn(1, MAX_LIMIT)
        )
        return ToolResult.Success(
            buildJsonObject {
                put("workspace", workspace)
                put("query", query)
                put("count", hits.size)
                put("hits", buildJsonArray {
                    hits.forEach { h ->
                        addJsonObject {
                            put("sessionId", h.sessionId)
                            put("sessionTitle", h.sessionTitle)
                            put("role", h.role)
                            put("snippet", h.content)
                            put("timestamp", h.timestamp)
                        }
                    }
                })
            }
        )
    }

    /** 读某个会话的消息（限当前工作区）。 */
    private suspend fun readSession(workspace: String, args: Map<String, JsonElement>, limit: Int?): ToolResult {
        val sessionId = (args["session_id"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (sessionId.isNullOrBlank()) return ToolResult.Error("read 需要 session_id", "MISSING_ARGS")
        val session = sessionUseCase.getSessionById(sessionId)
            ?: return ToolResult.Error("会话不存在：$sessionId", "SESSION_NOT_FOUND")
        // 跨工作区一律拒绝：工作区之间是有意隔离的。
        if (session.workspacePath != workspace) {
            return ToolResult.Error("只能读取当前工作区的会话（跨工作区不可见）", "CROSS_WORKSPACE_DENIED")
        }
        val messages = messagePersistenceUseCase.getMessagesOnce(sessionId)
            .filter {
                (it.role == MessageRole.USER.name || it.role == MessageRole.ASSISTANT.name) &&
                    !it.isCompacted && !it.isContextSummary && !it.isCompactionMarker
            }
        val take = (limit ?: DEFAULT_READ_LIMIT).coerceIn(1, MAX_LIMIT)
        return ToolResult.Success(
            buildJsonObject {
                put("id", session.id)
                put("title", session.title)
                put("workspace", session.workspacePath)
                put("totalMessages", messages.size)
                put("messages", buildJsonArray {
                    messages.takeLast(take).forEach { m ->
                        addJsonObject {
                            put("role", m.role)
                            put("timestamp", m.timestamp)
                            put("content", m.content.take(READ_CONTENT_MAX))
                        }
                    }
                })
            }
        )
    }

    /** 切换指定或当前会话绑定的供应商与模型（限当前工作区）。 */
    private suspend fun setSessionModel(
        workspace: String,
        context: AgentContext,
        args: Map<String, JsonElement>,
    ): ToolResult {
        val targetId = ((args["session_id"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: context.sessionId)?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("拿不到目标会话 id，请传入 session_id", "MISSING_SESSION_ID")
        val session = sessionUseCase.getSessionById(targetId)
            ?: return ToolResult.Error("会话不存在：$targetId", "SESSION_NOT_FOUND")
        if (session.workspacePath != workspace) {
            return ToolResult.Error("只能修改当前工作区的会话（跨工作区不可操作）", "CROSS_WORKSPACE_DENIED")
        }
        val model = (args["model"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("set_model 需要 model 参数", "MISSING_ARGS")
        val requestedProviderId = (args["provider_id"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
        val providerId = requestedProviderId ?: session.providerId?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("当前会话尚未绑定供应商，请同时传入 provider_id", "MISSING_PROVIDER_ID")
        val provider = aiProviderRepository.getProviderById(providerId)
            ?: return ToolResult.Error("供应商不存在：$providerId", "PROVIDER_NOT_FOUND")
        if (!provider.isEnabled) {
            return ToolResult.Error("供应商「${provider.name}」已禁用，请先启用或改用其他供应商", "PROVIDER_DISABLED")
        }
        if (provider.models.isNotEmpty() && model !in provider.models) {
            return ToolResult.Error(
                "供应商「${provider.name}」的模型列表中不存在「$model」（可用：${provider.models.take(10).joinToString(", ")}）",
                "MODEL_NOT_FOUND"
            )
        }
        sessionUseCase.updateProviderModel(targetId, providerId, model)
        return ToolResult.Success(buildJsonObject {
            put("sessionId", targetId)
            put("providerId", providerId)
            put("model", model)
            put("message", "已将会话模型切换为 $providerId / $model（将在下一次 LLM 请求生效）")
        })
    }

    /** 切换指定或当前会话的思考强度（限当前工作区）。 */
    private suspend fun setSessionReasoningEffort(
        workspace: String,
        context: AgentContext,
        args: Map<String, JsonElement>,
    ): ToolResult {
        val targetId = ((args["session_id"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?: context.sessionId)?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("拿不到目标会话 id，请传入 session_id", "MISSING_SESSION_ID")
        val session = sessionUseCase.getSessionById(targetId)
            ?: return ToolResult.Error("会话不存在：$targetId", "SESSION_NOT_FOUND")
        if (session.workspacePath != workspace) {
            return ToolResult.Error("只能修改当前工作区的会话（跨工作区不可操作）", "CROSS_WORKSPACE_DENIED")
        }
        val rawEffort = (args["reasoning_effort"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return ToolResult.Error("set_reasoning_effort 需要 reasoning_effort 参数", "MISSING_ARGS")
        val effort = ReasoningEffort.entries.firstOrNull {
            it.name.equals(rawEffort, ignoreCase = true) ||
                it.apiValue?.equals(rawEffort, ignoreCase = true) == true
        } ?: return ToolResult.Error(
            "不支持的思考强度：$rawEffort（支持 none / default / low / medium / high / xhigh / max）",
            "INVALID_ARGS"
        )
        sessionUseCase.updateReasoningEffort(targetId, effort.name)
        return ToolResult.Success(buildJsonObject {
            put("sessionId", targetId)
            put("reasoningEffort", effort.name)
            put("message", "已将会话思考强度切换为 ${effort.name}（将在下一次 LLM 请求生效）")
        })
    }
}
