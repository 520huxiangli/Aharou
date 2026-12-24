package com.aharou.feature.agent.domain.tool

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.permission.DisabledBuiltinTools
import com.aharou.feature.agent.domain.permission.PermissionRulesRepository
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ToolRegistry @Inject constructor(
    private val guard: ToolCallGuard? = null,
    private val permissionRules: PermissionRulesRepository? = null,
) {
    private companion object {
        const val TAG = "ToolRegistry"
    }
    // LinkedHashMap 保留注册顺序（内置工具固定顺序 + MCP 动态追加），避免工具增删后
    // 前缀顺序漂移打断隐式前缀缓存；synchronizedMap 保证并发注册/读取安全。
    private val tools = Collections.synchronizedMap(LinkedHashMap<String, AgentTool>())

    private data class Scope(val workspace: String, val session: String?, val anonymousTurn: String? = null)

    private fun AgentContext.scope(): Scope {
        val session = sessionId?.takeIf { it.isNotBlank() }
        return Scope(projectRoot.trim(), session, inputMessageId.takeIf { session == null })
    }

    private class Activation {
        val order = linkedMapOf<String, Long>()
        var sequence = 0L
        var running = 0
        var deleted = false
    }
    private val activations = mutableMapOf<Scope, Activation>()

    fun register(name: String, tool: AgentTool) {
        // 只诊断不阻断：注册失败会让工具凭空消失，比一条告警严重得多。
        if (tools.containsKey(name)) {
            FileLogger.w(TAG, "工具 $name 重复注册，后注册的会覆盖前者")
        }
        // ASK 却没有能力声明，等于告诉权限引擎「这个需确认的工具没有风险类别」，
        // 审计与远程动作白名单会少一层依据。新增工具时最容易漏这一行。
        // 诊断本身必须容错：读属性失败（测试里的 mock）不能反过来把注册搞崩。
        val missingCapabilities = runCatching {
            tool.capabilities.isEmpty() && tool.permissionPolicy == ToolPermissionPolicy.ASK
        }.getOrDefault(false)
        if (missingCapabilities) {
            FileLogger.w(TAG, "工具 $name 声明了 ASK 但没有 capabilities，权限判定缺少依据")
        }
        // 统一套一层重复调用守卫：模型拿完全相同的参数反复打同一个工具时直接拦下。
        tools[name] = wrapTool(tool)
    }

    /** 套上重复调用与回执守卫，供未挂全局工具表的会话所属工作区 MCP 工具获得同等保护。 */
    fun wrapTool(tool: AgentTool): AgentTool = guard?.wrap(tool) ?: tool

    fun getTool(name: String): AgentTool? {
        return tools[name]
    }

    fun unregister(name: String) {
        tools.remove(name)
        synchronized(activations) {
            val entries = activations.values.iterator()
            while (entries.hasNext()) {
                val active = entries.next()
                active.order.remove(name)
                if (active.running == 0 && active.order.isEmpty()) entries.remove()
            }
        }
    }

    fun getToolNames(): Set<String> {
        return synchronized(tools) { tools.keys.toSet() }
    }

    /**
     * 返回可用工具列表。PLAN 模式下仍返回全部工具定义（让 AI 知道这些工具存在，可在计划中引用），
     * 写操作工具由 [com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine] 在运行时拦截并返回 PLAN_MODE_REJECTED。
     */
    fun getAvailableTools(): List<AgentTool> {
        synchronized(tools) {
            // 按名字排序，而不是只靠注册顺序：内建工具在 `AgentModule` 里注册顺序固定，
            // 但 **MCP 工具是各服务器连上后异步追加的**，哪个服务器先回就先注册。
            // 连接快慢一抖，tools 数组顺序就变——而 tools 排在 system prompt 之前，
            // 是整条前缀里最靠前的一段，顺序一变整段缓存全废。
            return tools.values.sortedBy { it.name }
        }
    }

    /** 延迟加载工具的目录（名称 + 描述），供 `tool_search` 检索。 */
    fun getDeferredTools(): List<AgentTool> {
        synchronized(tools) {
            // 同样排序：tool_search 的目录顺序稳定，模型两次检索看到的结果才一致。
            return tools.values.filter { it.deferredLoading }.sortedBy { it.name }
        }
    }

    internal suspend fun <T> withTurn(context: AgentContext, block: suspend () -> T): T {
        val scope = context.scope()
        val active = synchronized(activations) {
            activations.getOrPut(scope, ::Activation).also { it.running++ }
        }
        try {
            return block()
        } finally {
            synchronized(activations) {
                active.running--
                if (active.running == 0 && (scope.session == null || active.deleted || active.order.isEmpty())) {
                    activations.remove(scope)
                    val id = scope.session
                    if (id == null) {
                        guard?.clearAnonymousTurn(context)
                    } else if (active.deleted && activations.none { it.key.session == id && it.value.running > 0 }) {
                        guard?.clearSession(id)
                    }
                }
            }
        }
    }

    // 删除记录不会取消在途轮次，等最后一个使用者退出，避免迟到的工具搜索重新留下记录。
    internal fun releaseSessions(ids: Set<String>) {
        synchronized(activations) {
            // 没展开过按需工具的会话也可能有调用历史。
            val ready = ids.toMutableSet()
            val entries = activations.entries.iterator()
            while (entries.hasNext()) {
                val (scope, active) = entries.next()
                val id = scope.session ?: continue
                if (id !in ids) continue
                if (active.running == 0) entries.remove() else {
                    active.deleted = true
                    ready.remove(id)
                }
            }
            ready.forEach { guard?.clearSession(it) }
        }
    }

    fun activate(names: Collection<String>, workspacePath: String? = null, sessionId: String? = null) =
        activate(names, Scope(workspacePath?.trim().orEmpty(), sessionId))

    internal fun activateForContext(names: Collection<String>, context: AgentContext) = activate(names, context.scope())

    private fun activate(names: Collection<String>, scope: Scope) {
        if (names.isEmpty()) return
        synchronized(activations) {
            val active = activations.getOrPut(scope, ::Activation)
            names.forEach { name -> active.order.getOrPut(name) { ++active.sequence } }
        }
    }

    fun activationOrder(name: String, workspacePath: String? = null, sessionId: String? = null): Long =
        synchronized(activations) { activations[Scope(workspacePath?.trim().orEmpty(), sessionId)]?.order?.get(name) ?: Long.MAX_VALUE }

    fun isActivated(name: String, workspacePath: String? = null, sessionId: String? = null): Boolean =
        activationOrder(name, workspacePath, sessionId) != Long.MAX_VALUE

    internal suspend fun disabledBuiltins(workspacePath: String?): Set<String> {
        val repository = permissionRules ?: return emptySet()
        val rules = if (workspacePath.isNullOrBlank()) repository.loadEffectiveForCurrentProject()
            else repository.loadEffectiveFor(workspacePath)
        return DisabledBuiltinTools.names(rules)
    }

    // 从本次允许的工具中取快照，不能在排序期间反复读会被并发修改的展开序号。
    internal suspend fun requestTools(tools: List<AgentTool>, context: AgentContext): List<AgentTool> {
        val names = synchronized(activations) {
            activations[context.scope()]?.order?.keys?.toList().orEmpty()
        }
        val (deferred, eager) = tools.partition { it.deferredLoading }
        val byName = deferred.associateBy { it.name }
        val disabled = disabledBuiltins(context.projectRoot)
        return (eager.sortedBy { it.name } + names.mapNotNull(byName::get)).filter {
            it.name !in disabled && it.availableForCatalog()
        }
    }

    fun hasTool(name: String): Boolean {
        return tools.containsKey(name)
    }
}

internal suspend fun AgentTool.availableForCatalog(): Boolean = try {
    isAvailable()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (_: Exception) {
    true
}
