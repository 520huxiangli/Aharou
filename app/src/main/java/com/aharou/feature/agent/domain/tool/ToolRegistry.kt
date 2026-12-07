package com.aharou.feature.agent.domain.tool

import com.aharou.core.util.FileLogger
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ToolRegistry @Inject constructor(
    private val guard: ToolCallGuard? = null,
) {
    private companion object {
        const val TAG = "ToolRegistry"
    }
    // LinkedHashMap 保留注册顺序（内置工具固定顺序 + MCP 动态追加），避免工具增删后
    // 前缀顺序漂移打断隐式前缀缓存；synchronizedMap 保证并发注册/读取安全。
    private val tools = Collections.synchronizedMap(LinkedHashMap<String, AgentTool>())

    /** 已展开的延迟加载工具名。只在 [activate] 里增长，[unregister] 时随之清理。 */
    private val activated = mutableSetOf<String>()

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
        synchronized(activated) { activated.remove(name) }
    }

    fun getToolNames(): Set<String> {
        return tools.keys.toSet()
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

    /** 展开一批延迟加载工具，使其进入后续每轮的 tools 数组。 */
    fun activate(names: Collection<String>) {
        synchronized(activated) { activated.addAll(names) }
    }

    /** 按会话工作区展开延迟加载工具，防止跨工作区同名 MCP 工具展开态互相污染。 */
    fun activate(names: Collection<String>, workspacePath: String?) {
        val ws = workspacePath?.trim().orEmpty()
        synchronized(activated) {
            activated.addAll(names)
            if (ws.isNotEmpty()) {
                names.forEach { activated.add("$ws|$it") }
            }
        }
    }

    fun isActivated(name: String): Boolean = synchronized(activated) { name in activated }

    fun isActivated(name: String, workspacePath: String?): Boolean = synchronized(activated) {
        val ws = workspacePath?.trim().orEmpty()
        if (ws.isNotEmpty() && "$ws|$name" in activated) true else name in activated
    }

    fun hasTool(name: String): Boolean {
        return tools.containsKey(name)
    }
}
