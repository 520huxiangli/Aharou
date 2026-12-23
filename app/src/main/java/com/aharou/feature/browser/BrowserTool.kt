package com.aharou.feature.browser

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * 浏览器自动化工具（browser）——Aharou 移植版。
 *
 * 引擎 = 自 上游项目 移植的 [BrowserTabPool] / [BrowserUseManager]
 * （"browser_use" 同语义）：最多 3 个标签页，动作集见 [BrowserAction]；
 * 截图以 JPEG 随结果返回（走图像通道）。
 */
class BrowserTool @Inject constructor(
    private val tabPool: BrowserTabPool
) : AgentTool() {

    private companion object {
        const val TAG = "BrowserTool"

        /** 不改变页面状态与会话配置的只读动作；与策略引擎的只读列表保持一致。 */
        val READ_ONLY_ACTIONS = setOf(
            "screenshot", "get_text", "get_readable", "get_backbone", "get_page_info",
            "find_elements", "list_tabs", "get_cookies", "fetch", "wait_for_dom_stable",
            "console", "wait", "extract",
        )
    }

    override val name = "browser"

    override val description =
        "控制内置浏览器（最多 3 个标签页，与 原版 的 browser_use 同引擎、同语义）。" +
            "action 取值：navigate/screenshot/click/type/get_text/scroll/get_page_info/execute_js/" +
            "find_elements/hover/get_readable/set_user_agent/set_viewport/get_backbone/fetch/" +
            "new_tab/close_tab/list_tabs/get_cookies/set_cookies/scroll_and_collect/wait_for_dom_stable/" +
            "console/wait/press/select/extract。" +
            "声明式抽取用 extract：不写 JS，只交字段声明——from 选容器（缺省整文档），" +
            "multiple 为真时每个容器匹配项各出一条记录，fields 是 {字段名: \"css\"} 或 " +
            "{字段名: {selector, attr, type}}（type=text/html/href/attr，默认 text），limit 缺省 50（超出截断）。" +
            "交互类动作用 selector（支持 CSS、text=、text*=、role=、ref=、xpath=，ref= 来自 get_backbone 的节点 ref）；" +
            "需要看到页面视觉内容时显式调用 action=screenshot（会作为图片返回）；" +
            "多标签操作可带 tab_id（缺省作用于当前激活标签）。"

    override val capabilities = setOf(ToolCapability.NETWORK_READ, ToolCapability.NETWORK_WRITE)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
        return if (action in READ_ONLY_ACTIONS) {
            setOf(ToolCapability.NETWORK_READ)
        } else {
            capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter("action", ParameterType.STRING, "浏览器动作", true,
            enum = BrowserAction.allValues),
        "url" to ToolParameter("url", ParameterType.STRING, "navigate/fetch/new_tab 的目标 URL", false),
        "selector" to ToolParameter("selector", ParameterType.STRING,
            "click/type/hover/find_elements/get_text/scroll/select/wait 的元素选择器（支持 CSS、text=、text*=、role=、ref=、xpath=）", false),
        "text" to ToolParameter("text", ParameterType.STRING, "type：要输入的文本；select：要选中的 option 的 value 或文本", false),
        "coordinate_x" to ToolParameter("coordinate_x", ParameterType.INTEGER, "click：按坐标点击的 X", false),
        "coordinate_y" to ToolParameter("coordinate_y", ParameterType.INTEGER, "click：按坐标点击的 Y", false),
        "direction" to ToolParameter("direction", ParameterType.STRING, "scroll 方向", false,
            enum = listOf("up", "down")),
        "amount" to ToolParameter("amount", ParameterType.INTEGER, "scroll 像素量（默认 500）", false),
        "script" to ToolParameter("script", ParameterType.STRING,
            "execute_js：JS 代码（支持 await / 顶层 return）", false),
        "user_agent" to ToolParameter("user_agent", ParameterType.STRING, "set_user_agent：UA 档位", false,
            enum = UserAgentProfile.entries.map { it.value }),
        "max_depth" to ToolParameter("max_depth", ParameterType.INTEGER, "get_backbone：DOM 树深度（默认 5）", false),
        "tab_id" to ToolParameter("tab_id", ParameterType.INTEGER, "目标标签页 ID", false),
        "full_page" to ToolParameter("full_page", ParameterType.BOOLEAN, "screenshot：整页截图（默认 false）", false),
        "viewport_width" to ToolParameter("viewport_width", ParameterType.INTEGER, "set_viewport：宽（CSS px）", false),
        "viewport_height" to ToolParameter("viewport_height", ParameterType.INTEGER, "set_viewport：高（CSS px）", false),
        "reset" to ToolParameter("reset", ParameterType.BOOLEAN, "set_viewport：清除会话级覆盖", false),
        "keywords" to ToolParameter("keywords", ParameterType.ARRAY, "get_cookies/scroll_and_collect：关键词过滤", false,
            itemsSchema = mapOf("type" to "string")),
        "fuzzy" to ToolParameter("fuzzy", ParameterType.BOOLEAN, "get_cookies：模糊匹配（默认 false）", false),
        "item_selector" to ToolParameter("item_selector", ParameterType.STRING, "scroll_and_collect：条目选择器", false),
        "scroll_count" to ToolParameter("scroll_count", ParameterType.INTEGER, "scroll_and_collect：滚动次数（默认 10）", false),
        "timeout" to ToolParameter("timeout", ParameterType.INTEGER, "wait_for_dom_stable/wait：超时毫秒", false),
        "condition" to ToolParameter("condition", ParameterType.STRING,
            "wait：等待条件（selector=元素 / text=精确文本 / text*=包含文本 / domStable）", false),
        "key" to ToolParameter("key", ParameterType.STRING,
            "press：按键名（Enter/Escape/Tab/ArrowUp/ArrowDown/ArrowLeft/ArrowRight/Backspace/Delete/空格）", false),
        "level" to ToolParameter("level", ParameterType.STRING, "console：日志级别过滤", false,
            enum = listOf("error", "warning", "debug", "log")),
        "clear" to ToolParameter("clear", ParameterType.BOOLEAN, "console：读取后清空缓冲（默认 false）", false),
        "from" to ToolParameter("from", ParameterType.STRING, "extract：容器选择器（缺省整个文档）", false),
        "multiple" to ToolParameter("multiple", ParameterType.BOOLEAN,
            "extract：每个容器匹配项各出一条记录（默认 false）", false),
        "fields" to ToolParameter("fields", ParameterType.OBJECT,
            "extract：字段声明，{字段名: \"css 选择器\"} 取文本，或 {字段名: {selector, attr, type}}" +
                "（type=text/html/href/attr；给 attr 时 type 默认 attr）", false),
        "limit" to ToolParameter("limit", ParameterType.INTEGER, "extract：最多返回记录数（默认 50，超出截断）", false),
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext,
    ): ToolResult {
        tabPool.bindAgentContext(
            sessionId = context.sessionId,
            workspaceRoot = context.projectRoot,
        )
        return executeInternal(args, context.projectRoot)
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        executeInternal(args, explicitWorkspaceRoot = null)

    private suspend fun executeInternal(
        args: Map<String, JsonElement>,
        explicitWorkspaceRoot: String?,
    ): ToolResult {
        val json = JsonObject(args).toString()
        val input = BrowserActionInput.parse(json)
            ?: return ToolResult.Error("无效的 browser 参数（检查 action 与必填项）", "INVALID_INPUT")
        return try {
            val rawResult = tabPool.execute(input)
            val result = persistFetchedFileIfNeeded(rawResult, explicitWorkspaceRoot)
            val data = buildJsonObject {
                put("result", result.text)
                result.pageURL?.let { put("pageURL", it) }
                result.tabId?.let { put("tabId", it) }
                result.imageFilePath?.let { put("imagePath", it) }
                result.fetchedFileName?.let { put("fetchedFileName", it) }
                result.savedPath?.let { put("savedPath", it) }
            }
            if (result.success) {
                val images = result.base64Image?.let {
                    listOf(AgentImage(mimeType = "image/jpeg", base64Data = it))
                } ?: emptyList()
                ToolResult.Success(data, images)
            } else {
                ToolResult.Error(result.text, "BROWSER_ACTION_FAILED")
            }
        } catch (e: CancellationException) {
            // 用户停止时不能当成「浏览器操作失败」：取消要原样透传，否则上层会把它当普通失败结果回给模型。
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "browser action failed: ${e.message}", e)
            ToolResult.Error("浏览器操作失败: ${e.message}")
        }
    }

    /**
     * `action="fetch"` 在页面上下文里拿到字节后只存在内存中，必须在此处写入当前有效工作区
     * 并回填真实落盘文件名与路径，模型下一轮才能用 `readFile` / `Bash` 读取。
     */
    private suspend fun persistFetchedFileIfNeeded(
        result: BrowserActionResult,
        explicitWorkspaceRoot: String?,
    ): BrowserActionResult {
        val bytes = result.fetchedFileData ?: return result
        val rawName = result.fetchedFileName ?: "fetch_${System.currentTimeMillis()}.bin"
        return withContext(Dispatchers.IO) {
            val wsDir = tabPool.resolveEffectiveWorkspaceDir(explicitWorkspaceRoot)
            val dest = BrowserWorkspaceFiles.uniqueFile(wsDir, rawName)
            try {
                dest.writeBytes(bytes)
            } catch (e: Exception) {
                dest.delete()
                throw e
            }
            val agentPath = BrowserWorkspaceFiles.formatAgentReadablePath(dest, wsDir)
            val updatedText = buildString {
                val replaced = if (result.text.contains("  Filename: $rawName")) {
                    result.text.replaceFirst("  Filename: $rawName", "  Filename: ${dest.name}\n  Saved to: $agentPath")
                } else {
                    result.text + "\n  Saved to: $agentPath"
                }
                append(replaced)
            }
            result.copy(
                text = updatedText,
                fetchedFileName = dest.name,
                savedPath = dest.absolutePath,
            )
        }
    }
}
