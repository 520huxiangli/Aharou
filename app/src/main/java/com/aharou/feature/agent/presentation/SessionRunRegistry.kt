package com.aharou.feature.agent.presentation

import androidx.compose.runtime.mutableStateMapOf
import com.aharou.feature.agent.domain.workflow.ToolArgsProgress
import com.aharou.feature.agent.presentation.component.SubAgentCardState
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** 单次工具耗时表最多保留的条目数（最近这么多条工具行显示耗时）。 */
private const val MAX_TOOL_DURATIONS = 200

/**
 * 会话级的「谁在跑」状态：运行中的 job、停止占位、界面状态、活跃会话集合、工具参数快照。
 *
 * 与运行协调器同为 [Singleton]，即使 Activity / ViewModel 重建，运行中的会话态也不会丢失。
 *
 * 注意：这里**不加锁也不做线程约束**，与原先一致的用法是只在主线程读写（停止、主循环收尾都在主线程）。
 */
@Singleton
class SessionRunRegistry @Inject constructor() {

    /**
     * 会话执行的进程级作用域。
     *
     * 主对话与子代理的协程必须挂在这里而不是 `viewModelScope`：后者随 Activity 重建 / 离开聊天页
     * 而取消，表现为「切出去再回来，正在跑的任务和子代理全没了」。
     */
    val executionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 当前选中会话（跨 ViewModel 重建保留，避免回来时被重挑到别的会话）。 */
    val currentSessionId = MutableStateFlow<String?>(null)

    /** 当前工作区路径（同上）。 */
    val currentWorkspace = MutableStateFlow("")

    /** 进程级订阅（子代理事件、后台命令回调等）只允许挂一次，避免 ViewModel 重建后重复消费。 */
    private val processInitOnce = AtomicBoolean(false)

    fun runProcessInitOnce(block: () -> Unit) {
        if (processInitOnce.compareAndSet(false, true)) block()
    }

    /** 会话 id → 正在跑的那一轮 job。 */
    val jobs: MutableMap<String, Job> = mutableMapOf()

    /** 会话 id → 停止占位。停止期间新消息据此排队，收尾时 complete 放行等待者。 */
    val stopping: MutableMap<String, CompletableDeferred<Unit>> = mutableMapOf()

    /** 界面状态（每个会话一份，供侧栏与输入框判断）。 */
    val agentStates: MutableStateFlow<Map<String, AgentUIState>> = MutableStateFlow(emptyMap())

    /** 有活跃 job 的会话 id 集合。 */
    val activeSessions: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** 正在执行斜杠命令的会话：命令期间同样算忙，但不注册 job。 */
    val runningCommandSessions: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** 工具参数流式累积（key = 消息 id），停止时用它补齐被中断工具的调用参数。 */
    val toolArgsByMsgId: MutableMap<String, String> = mutableMapOf()

    /** 已强制停止、不需再向父会话播报的子代理 runId。 */
    val suppressedSubAgentStops: MutableSet<String> = mutableSetOf()

    /** 各会话「最后一轮是否正常完成」集合。 */
    val completedSessions: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** 每次单次 LLM 请求返回事件流。 */
    val llmCallEvents: MutableSharedFlow<LlmCallEvent> = MutableSharedFlow(extraBufferCapacity = 16)

    /** 工具参数准备态（按会话 id 保存）。 */
    val preparingToolNames: MutableStateFlow<Map<String, String>> = MutableStateFlow(emptyMap())
    val preparingToolProgress: MutableStateFlow<Map<String, ToolArgsProgress>> = MutableStateFlow(emptyMap())

    /** 思考过程耗时（毫秒）：key = 助手消息 id。 */
    val reasoningDurations = mutableStateMapOf<String, Long>()

    /**
     * 单次工具耗时（毫秒）：key = 工具消息 id。
     *
     * 只存在于本次进程：耗时由「开始 / 结束」两条事件相减得出，不落库（工具行重写时会换成新的
     * 时间戳，起点存不下来），重启 App 后的历史工具行不显示耗时——宁可不显示，也不编一个数。
     */
    val toolDurations = mutableStateMapOf<String, Long>()
    private val toolStartedAt = HashMap<String, Long>()

    fun markToolStarted(msgId: String, at: Long = System.currentTimeMillis()) {
        toolStartedAt[msgId] = at
    }

    fun markToolFinished(msgId: String, at: Long = System.currentTimeMillis()) {
        val start = toolStartedAt.remove(msgId) ?: return
        toolDurations[msgId] = (at - start).coerceAtLeast(0)
        // 长会话里工具调用可能上千条，只留最近的以免这张表无限长。
        if (toolDurations.size > MAX_TOOL_DURATIONS) {
            toolDurations.keys.take(toolDurations.size - MAX_TOOL_DURATIONS).forEach { toolDurations.remove(it) }
        }
    }

    /** 每会话「消息 id → 轮 key」。 */
    val turnMessageKeys = mutableStateMapOf<String, Map<String, String>>()

    /** 子代理派发卡片状态（key = 子会话 id）。 */
    internal val subAgentCards: MutableStateFlow<Map<String, SubAgentCardState>> = MutableStateFlow(emptyMap())

    fun setPreparingTool(sessionId: String, toolName: String?, argsProgress: ToolArgsProgress? = null) {
        val currentNames = preparingToolNames.value
        if (toolName == null) {
            if (currentNames.containsKey(sessionId)) preparingToolNames.value = currentNames - sessionId
        } else if (currentNames[sessionId] != toolName) {
            preparingToolNames.value = currentNames + (sessionId to toolName)
        }
        val currentProgress = preparingToolProgress.value
        if (argsProgress == null) {
            if (currentProgress.containsKey(sessionId)) preparingToolProgress.value = currentProgress - sessionId
        } else if (currentProgress[sessionId] != argsProgress) {
            preparingToolProgress.value = currentProgress + (sessionId to argsProgress)
        }
    }
}
