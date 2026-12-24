package com.aharou.feature.agent.domain.tool

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.google.gson.Gson
import dagger.Lazy
import javax.inject.Inject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 按需加载工具的发现入口：在按需内置工具与 MCP 工具目录里按关键词搜索，
 * 命中后把这些工具的完整定义放进后续每轮的 tools 数组。
 *
 * 为什么需要它：MCP 的工具定义每轮都完整注入时，几个 server 就能吃掉几十万 token，
 * 而单轮实际只会用到其中一两个。改成「平时只给目录、命中才展开」后，
 * 上下文里只留真正要用到的 schema。
 */
class ToolSearchTool private constructor(
    private val toolRegistry: Lazy<ToolRegistry>,
    private val mcpManager: Lazy<McpManager>?,
    @Suppress("UNUSED_PARAMETER") marker: Unit,
) : AgentTool() {

    @Inject
    constructor(
        // 必须是 Lazy：ToolRegistry 的 provider 要把本工具注册进去，直接注入会形成依赖环。
        toolRegistry: Lazy<ToolRegistry>,
        mcpManager: Lazy<McpManager>,
    ) : this(toolRegistry = toolRegistry, mcpManager = mcpManager, marker = Unit)

    constructor(toolRegistry: Lazy<ToolRegistry>) : this(toolRegistry = toolRegistry, mcpManager = null, marker = Unit)

    private companion object {
        const val TAG = "ToolSearchTool"

        /** 单次最多展开的工具数：一次展开太多，等于把刚省下的上下文又还回去。 */
        const val MAX_RESULTS = 10

        /** 单个工具参数 schema 的截断长度，防止一个巨型 schema 独占返回。 */
        const val SCHEMA_MAX_CHARS = 1_200

        val gson = Gson()
    }

    override val name = "tool_search"

    override val description =
        "在当前会话中搜索并展开按需内置工具和 MCP 工具。" +
            "query 传关键词，多个词用空格分隔且需全部命中；留空则匹配全部，返回的工具也会展开。" +
            "命中的工具会立即展开，从下一轮起可直接调用。"

    // 纯目录查询，不改动任何外部状态，无需逐次过用户审核。
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE

    override val parameters: Map<String, ToolParameter> = mapOf(
        "query" to ToolParameter(
            name = "query",
            type = ParameterType.STRING,
            description = "搜索关键词（工具名或用途），多个词用空格分隔；留空列出全部。",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        searchAndActivate(args, workspacePath = null, context = null)

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult = searchAndActivate(args, context.projectRoot, context)

    private suspend fun searchAndActivate(
        args: Map<String, JsonElement>,
        workspacePath: String?,
        context: AgentContext?
    ): ToolResult {
        val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val registry = toolRegistry.get()
        val ws = workspacePath?.trim().orEmpty()
        val manager = mcpManager?.get()
        val disabled = registry.disabledBuiltins(workspacePath)
        val rawCatalog = if (ws.isNotEmpty() && manager != null && ws != manager.activeWorkspacePath) {
            // 后台会话工作区与当前全局活动工作区不一致时，按本会话所属工作区读取 MCP 目录，避免搜到其他项目的 server。
            val nonMcpDeferred = registry.getDeferredTools().filterNot { it.name.startsWith("mcp__") }
            (nonMcpDeferred + manager.getToolsForWorkspace(ws)).sortedBy { it.name }
        } else {
            registry.getDeferredTools()
        }.filter { it.name !in disabled && it.availableForCatalog() }
        val catalog = context?.agentDefinition?.let { def ->
            val allowed = def.filterToolNames(rawCatalog.map { it.name }).toSet()
            rawCatalog.filter { it.name in allowed }
        } ?: rawCatalog
        if (catalog.isEmpty()) {
            return ToolResult.Success(JsonPrimitive("当前会话没有可用的按需工具。"))
        }

        val terms = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val matched = if (terms.isEmpty()) {
            catalog
        } else {
            catalog.filter { tool ->
                val haystack = "${tool.name} ${tool.description}".lowercase()
                terms.all { haystack.contains(it) }
            }
        }
        if (matched.isEmpty()) {
            return ToolResult.Success(
                JsonPrimitive(
                    "没有匹配「$query」的工具。目录里现有 ${catalog.size} 个工具，" +
                        "换个关键词重试，或留空 query 列出全部。"
                )
            )
        }

        val picked = matched.take(MAX_RESULTS)
        val names = picked.map { it.name }
        if (context == null) registry.activate(names) else registry.activateForContext(names, context)
        FileLogger.i(TAG, "tool_search「$query」匹配 ${matched.size} 个，展开 ${picked.size} 个")

        val text = buildString {
            append("已展开 ${picked.size} 个工具，从下一轮起可直接调用：")
            if (matched.size > picked.size) {
                append("（共匹配 ${matched.size} 个，单次最多展开 $MAX_RESULTS 个，可用更具体的关键词缩小范围）")
            }
            picked.forEachIndexed { index, tool ->
                append("\n\n${index + 1}. ${tool.name}")
                if (tool.deferredLoading) append("  [按需加载]")
                append("\n   ${tool.description}")
                val schema = runCatching { gson.toJson(tool.toJsonSchema()) }.getOrDefault("{}")
                append("\n   参数 schema：${schema.take(SCHEMA_MAX_CHARS)}")
            }
        }
        return ToolResult.Success(JsonPrimitive(text))
    }
}
