package com.aharou.feature.agent.domain.tool.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.PendingToolPermission
import com.aharou.feature.agent.domain.tool.StreamingAgentTool
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.ToolStreamEvent
import com.aharou.feature.terminal.domain.TabInfo
import com.aharou.feature.terminal.domain.TerminalSessionProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 取出 JSON 字符串参数的「真实内容」。
 *
 * 注意：不能用 `toString().removeSurrounding("\"")`：[toString] 返回 JSON 序列化形式（外层带引号、
 * 内部引号被转义成 `\"`），剥掉外层引号后内部仍是字面 `\"`，会把 `echo "*.vue"` 变成
 * `echo \"*.vue\"` 导致 shell 把引号当字面输出。必须用 [jsonPrimitive]/[contentOrNull] 取解码后内容。
 */
private fun JsonElement.asPlainString(): String? =
    (this as? JsonPrimitive)?.contentOrNull

/**
 * 解析标签 id 列表。
 *
 * 正规形态是 JSON 数组（`["term-1","term-2"]`），但模型经常把数组写成 `"term-1, term-2"`
 * 这种字符串，故字符串形态再按逗号/分号/空白切开，避免一次调用整批失败。
 */
private fun parseTabIds(element: JsonElement?): List<String> {
    val raw = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> element.contentOrNull?.split(',', ';', ' ', '\n', '\t').orEmpty()
        else -> emptyList()
    }
    return raw.map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * 按行保留匹配给定正则的行（行内任意位置命中即可），用于从大段日志里挑关键行。
 * 用 `lineSequence()` 切行，`\n` / `\r\n` / `\r` 都算换行。
 */
private fun filterOutputLines(output: String, regex: Regex): List<String> =
    output.lineSequence().filter { regex.containsMatchIn(it) }.toList()

/**
 * 统一的后台终端会话工具：用一个 `action` 参数区分三种操作，把原先的
 * `run_background_command` / `send_terminal_input` / `read_terminal_output` 三个工具合一。
 *
 * - `start`：把长驻命令（如 `npm run dev`、服务进程）开在一个常驻后台终端标签里，立即返回 tab_id，
 *   不阻塞等待。命令进程持续运行，AI 之后凭返回的 id 用 send/read 继续。
 * - `send`：按 tab_id 向某个后台或交互终端发送一行命令/输入（默认自动回车执行），随后短暂捕获输出。
 * - `key`：按 tab_id 发送常见快捷键/控制字符（如 Ctrl-C、Ctrl-D、方向键）。
 * - `read`：按 tab_id 读取该终端自上次返回之后新增的输出（含后台命令实时日志）；省略 tab_id 则列出所有标签；
 *   可用 `filter` 传正则，只对本次新增的行做筛选；需要完整历史时传 `full=true`。
 * - `close`：按 tab_id 关闭并销毁某个终端标签；也可用 `tab_ids` 一次关闭多个。
 *
 * 授权：start 动作按 shell 命令前缀匹配（见 [com.aharou.feature.agent.domain.permission.ToolPermissionPolicyEngine]），
 * send 动作按输入内容匹配，key/read/close 按整工具匹配。
 */
class TerminalSessionTool @Inject constructor(
    private val sessionManager: TerminalSessionProvider,
    private val outputCursor: TerminalOutputCursor
) : AgentTool(), StreamingAgentTool {
    private companion object {
        const val TAG = "TerminalSessionTool"

        /** start 启动后捕获初始输出的最长时间（毫秒）：命令若提前退出则立即返回，否则最多等满。 */
        const val START_CAPTURE_MS = 5_000L

        /** 轮询命令是否退出的间隔（毫秒）。 */
        const val START_POLL_INTERVAL_MS = 200L

        val SUPPORTED_KEYS = listOf(
            "ctrl+c",
            "ctrl+d",
            "ctrl+z",
            "ctrl+l",
            "ctrl+u",
            "ctrl+w",
            "esc",
            "tab",
            "enter",
            "up",
            "down",
            "left",
            "right"
        )
    }

    override val name = "terminal"
    override val description =
        "管理常驻后台终端会话（启动命令、发输入/快捷键、读输出、关闭标签）。会自行结束且需等结果的任务用 start + notify=true（结束后系统主动通知，勿轮询）；常驻服务用 notify=false，需要时再 read。中断前台进程用 key=ctrl+c。任务完成后可关闭自己创建的临时标签（close），常驻服务与用户手动开的标签不要关；一次性任务（notify=true）的标签在回合结束、进程已退出后也会被自动关闭。send 与 read 默认只返回自上次返回之后新增的输出，不要因为看不到旧内容就重发命令；需要回看完整历史用 read 的 full=true。read 传 filter 正则时只筛选本次新增的行；要一次关多个临时标签用 close 的 tab_ids（与 tab_id 合并去重）。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (actionOf(args)) {
            "read" -> setOf(ToolCapability.READ_WORKSPACE)
            else -> capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：start=启动后台命令；send=向终端发输入；key=发送快捷键；read=读终端新增输出（full=true 读完整历史，可用 filter 正则筛选）；close=关闭终端标签（可用 tab_ids 批量关闭）",
            required = true,
            enum = listOf("start", "send", "key", "read", "close")
        ),
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "start 必填：要在后台运行的 shell 命令，如 'npm run dev'",
            required = false
        ),
        "title" to ToolParameter(
            name = "title",
            type = ParameterType.STRING,
            description = "start 可选：标签显示名；不填则用 tab id",
            required = false
        ),
        "notify" to ToolParameter(
            name = "notify",
            type = ParameterType.BOOLEAN,
            description = "start 可选：命令结束后是否由系统通知 AI。true 用于编译/测试等会自行结束的任务（start 只捕获约 5 秒初始输出，结束后通知，勿轮询）；false（默认）用于 dev server 等常驻服务，标签保活可复用。",
            required = false
        ),
        "tab_id" to ToolParameter(
            name = "tab_id",
            type = ParameterType.STRING,
            description = "send/key/read/close 用：目标终端标签 id，如 'term-2'；read 省略则列出所有标签；close 可改用 tab_ids 批量关闭",
            required = false
        ),
        "tab_ids" to ToolParameter(
            name = "tab_ids",
            type = ParameterType.ARRAY,
            description = "close 可选：要关闭的终端标签 id 数组，如 [\"term-1\",\"term-2\"]；与 tab_id 同时给时合并去重，不存在的 id 在结果里单独汇报",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "filter" to ToolParameter(
            name = "filter",
            type = ParameterType.STRING,
            description = "read 可选：按行筛选本次返回内容的正则表达式（Java 语法，区分大小写，可加 (?i) 忽略大小写），只返回匹配的行；无匹配时返回提示与本次行数；非法正则返回 INVALID_REGEX",
            required = false
        ),
        "full" to ToolParameter(
            name = "full",
            type = ParameterType.BOOLEAN,
            description = "read 可选：设为 true 返回该标签的完整历史输出；默认只返回自上次 send/read 之后新增的部分",
            required = false
        ),
        "input" to ToolParameter(
            name = "input",
            type = ParameterType.STRING,
            description = "send 必填：要发送的命令或文本",
            required = false
        ),
        "key" to ToolParameter(
            name = "key",
            type = ParameterType.STRING,
            description = "key 必填：要发送的快捷键/控制字符。常用：ctrl+c 中断前台进程，ctrl+d 发送 EOF，ctrl+z 挂起，esc/tab/enter/方向键用于交互程序",
            required = false,
            enum = SUPPORTED_KEYS
        ),
        "submit" to ToolParameter(
            name = "submit",
            type = ParameterType.BOOLEAN,
            description = "send 可选：是否在末尾追加回车以执行该命令，默认 true",
            required = false
        ),
        "elevate" to ToolParameter(
            name = "elevate",
            type = ParameterType.BOOLEAN,
            description = "提权重试：start/send 的命令因内置安全防护（灾难性删除等）被拒且确有必要时，置为 true 重试，会弹窗请用户一次性授权（不可记忆）。置 true 时必须同时给 reason。PLAN 模式下无效。",
            required = false
        ),
        "reason" to ToolParameter(
            name = "reason",
            type = ParameterType.STRING,
            description = "提权理由：elevate=true 时必填。写清这次为什么非执行不可，会连同命令一起展示给用户确认。",
            required = false
        )
    )

    private fun actionOf(args: Map<String, JsonElement>): String =
        args["action"]?.asPlainString()?.trim()?.lowercase() ?: ""

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission = when (actionOf(args)) {
        "start" -> {
            val command = args["command"]?.asPlainString() ?: "未知命令"
            val title = args["title"]?.asPlainString()
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认启动后台命令",
                summary = command,
                details = "后台标签：${title?.takeIf { it.isNotBlank() } ?: "自动命名"}\n命令会持续运行，直到进程退出或手动停止。",
                argsPreview = argsPreview
            )
        }
        "send" -> {
            val tabId = args["tab_id"]?.asPlainString() ?: "未知标签"
            val input = args["input"]?.asPlainString() ?: "未知输入"
            val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认发送终端输入",
                summary = input,
                details = "目标终端：$tabId\n自动回车执行：${if (submit) "是" else "否"}",
                argsPreview = argsPreview
            )
        }
        "key" -> {
            val tabId = args["tab_id"]?.asPlainString() ?: "未知标签"
            val key = args["key"]?.asPlainString() ?: "未知快捷键"
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认发送终端快捷键",
                summary = key,
                details = "目标终端：$tabId",
                argsPreview = argsPreview
            )
        }
        "close" -> {
            val ids = (parseTabIds(args["tab_ids"]) + parseTabIds(args["tab_id"])).distinct()
            val label = ids.joinToString("、").ifBlank { "未知标签" }
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = if (ids.size > 1) "确认关闭 ${ids.size} 个终端标签" else "确认关闭终端标签",
                summary = label,
                details = if (ids.size > 1) {
                    "将关闭终端 $label 共 ${ids.size} 个标签，并终止其中仍在运行的进程。"
                } else {
                    "将关闭终端 $label，并终止其中仍在运行的进程。"
                },
                argsPreview = argsPreview
            )
        }
        else -> {
            val tabId = args["tab_id"]?.asPlainString()
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认读取终端输出",
                summary = tabId?.takeIf { it.isNotBlank() } ?: "列出所有标签",
                details = if (tabId.isNullOrBlank()) "列出当前所有终端标签及其状态" else "读取终端 $tabId 的当前输出",
                argsPreview = argsPreview
            )
        }
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = execute(args, null)

    /** 非流式兜底路径也带上发起会话上下文，与 [executeStream] 保持一致（后台命令通知能回投到源会话，
     *  新建标签绑定源会话的工作区）。 */
    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext
    ): ToolResult {
        // 与 Bash 工具同规矩：提权必须说明理由，理由随命令一起进确认弹窗。
        val elevating = args["elevate"]?.asPlainString()?.trim()?.lowercase() == "true"
        if (elevating && args["reason"]?.asPlainString()?.trim().isNullOrEmpty()) {
            return ToolResult.Error(
                "提权必须说明理由：在 reason 参数里写清这次为什么非执行不可（会展示给用户确认）。",
                "ELEVATE_REASON_REQUIRED"
            )
        }
        return execute(args, context)
    }

    private suspend fun execute(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): ToolResult =
        when (actionOf(args)) {
            "start" -> start(args, context)
            "send" -> send(args, context)
            "key" -> sendKey(args, context)
            "read" -> read(args, context)
            "close" -> close(args, context)
            else -> ToolResult.Error("缺少或非法的 action 参数（应为 start/send/key/read/close）")
        }

    /**
     * 事件流路径下，让 start/send 像 Bash 一样把等待窗口内的新输出实时推给 UI。
     * 其它动作保持非流式语义，直接返回最终结果。
     */
    override fun executeStream(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext
    ): Flow<ToolStreamEvent> = flow {
        when (actionOf(args)) {
            "start" -> streamStart(args, context)
            "send" -> streamSend(args, context)
            else -> emit(ToolStreamEvent.Completed(execute(args, context)))
        }
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ToolStreamEvent>.streamStart(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext
    ) {
        val command = args["command"]?.asPlainString()
        if (command == null) {
            emit(ToolStreamEvent.Completed(ToolResult.Error("start 操作缺少必需参数: command")))
            return
        }
        val title = args["title"]?.asPlainString()
        val notify = args["notify"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        val tabId = try {
            withContext(Dispatchers.Main) {
                sessionManager.startBackgroundCommand(
                    command,
                    title,
                    notify,
                    context.sessionId,
                    context.projectRoot
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动后台命令失败: $command", e)
            emit(ToolStreamEvent.Completed(ToolResult.Error("启动后台命令失败: ${e.message}")))
            return
        }

        FileLogger.i(TAG, "后台命令已启动 tab=$tabId(流式捕获): $command")
        captureOutputFor(tabId, initialOutput = "")
        val result = withContext(Dispatchers.Main) { capturedFullResult(tabId, actionLabel = "start") }
        emit(ToolStreamEvent.Completed(result))
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ToolStreamEvent>.streamSend(
        args: Map<String, JsonElement>, context: AgentContext
    ) {
        val tabId = args["tab_id"]?.asPlainString()
        if (tabId.isNullOrBlank()) {
            emit(ToolStreamEvent.Completed(ToolResult.Error("send 操作缺少必需参数: tab_id")))
            return
        }
        val input = args["input"]?.asPlainString()
        if (input == null) {
            emit(ToolStreamEvent.Completed(ToolResult.Error("send 操作缺少必需参数: input")))
            return
        }
        val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true

        val sent = withContext(Dispatchers.Main) {
            val before = sessionManager.getTabOutput(tabId) ?: return@withContext null
            val note = ownershipNote(tabId, context)
            if (sessionManager.sendInput(tabId, input, appendNewline = submit)) before to note else null
        }
        if (sent == null) {
            emit(ToolStreamEvent.Completed(ToolResult.Error("未找到终端标签: $tabId")))
            return
        }
        val (before, note) = sent
        FileLogger.i(TAG, "向 $tabId 发送输入(流式捕获): $input")

        captureOutputFor(tabId, initialOutput = before)
        val result = withContext(Dispatchers.Main) { capturedDeltaResult(tabId, note) }
        emit(ToolStreamEvent.Completed(result))
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<ToolStreamEvent>.captureOutputFor(
        tabId: String,
        initialOutput: String
    ) {
        var elapsed = 0L
        var lastOutput = initialOutput
        while (elapsed < START_CAPTURE_MS) {
            delay(START_POLL_INTERVAL_MS)
            elapsed += START_POLL_INTERVAL_MS

            val output = withContext(Dispatchers.Main) { sessionManager.getTabOutput(tabId) }
                ?: break
            val delta = outputDelta(lastOutput, output)
            if (delta.isNotEmpty()) {
                emit(ToolStreamEvent.Progress(delta))
                lastOutput = output
            }
        }
    }

    /**
     * 启动后台命令标签，并捕获最多 [START_CAPTURE_MS] 毫秒内的初始输出后返回。
     *
     * 不像普通 start 那样只返回 tab_id 就结束——那样 AI 还得再调一次 read 才知道命令有没有立刻报错
     * （如命令不存在、端口被占）。这里启动后轮询：命令提前退出则立即返回（早失败早看见），否则等满
     * [START_CAPTURE_MS] 抓一段初始输出（dev server 的启动横幅、首次报错等通常都在这几秒内）。
     * 返回对象含 tab_id / 是否仍在运行 / 捕获到的输出，AI 据此判断要不要继续 send/read。
     *
     * TerminalSessionManager 内部需主线程，故整段切到 Main。
     */
    private suspend fun start(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): ToolResult = withContext(Dispatchers.Main) {
        val command = args["command"]?.asPlainString()
            ?: return@withContext ToolResult.Error("start 操作缺少必需参数: command")
        val title = args["title"]?.asPlainString()
        val notify = args["notify"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        try {
            // 新建标签绑定发起会话的工作区：proot 挂载写死在进程 argv 里，用全局工作区会在切工作区后落错仓库。
            val tabId = sessionManager.startBackgroundCommand(command, title, notify, context?.sessionId, context?.projectRoot)
            FileLogger.i(TAG, "后台命令已启动 tab=$tabId: $command")

            // 轮询捕获初始输出：命令退出则提前结束，否则最多等满 START_CAPTURE_MS。
            var elapsed = 0L
            while (elapsed < START_CAPTURE_MS) {
                delay(START_POLL_INTERVAL_MS)
                elapsed += START_POLL_INTERVAL_MS
                val running = sessionManager.listTabs().firstOrNull { it.id == tabId }?.running ?: false
                if (!running) break
            }

            val running = sessionManager.listTabs().firstOrNull { it.id == tabId }?.running ?: false
            val output = sessionManager.getTabOutput(tabId) ?: ""
            outputCursor.mark(tabId, output)
            FileLogger.v(TAG, "start 捕获 tab=$tabId running=$running 输出 ${output.length} 字符")
            ToolResult.Success(
                JsonObject(
                    mapOf(
                        "tab_id" to JsonPrimitive(tabId),
                        "running" to JsonPrimitive(running),
                        "output" to JsonPrimitive(output)
                    )
                )
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动后台命令失败: $command", e)
            ToolResult.Error("启动后台命令失败: ${e.message}")
        }
    }

    /**
     * 向指定终端发送一行输入，默认回车执行，并等待一小段时间捕获输出。
     *
     * 与 start 保持一致：返回 tab_id / running / output，避免 AI 发送命令后必须再手动 read 一次
     * 才能看到即时结果。output 只含本次发送后新增的部分，不回放整段 transcript。
     * 交互 shell 没有可靠的“命令结束”信号，因此这里固定等待 [START_CAPTURE_MS]。
     */
    private suspend fun send(args: Map<String, JsonElement>, context: AgentContext?): ToolResult = withContext(Dispatchers.Main) {
        val tabId = args["tab_id"]?.asPlainString()
            ?: return@withContext ToolResult.Error("send 操作缺少必需参数: tab_id")
        val input = args["input"]?.asPlainString()
            ?: return@withContext ToolResult.Error("send 操作缺少必需参数: input")
        val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true
        val note = ownershipNote(tabId, context)
        val ok = sessionManager.sendInput(tabId, input, appendNewline = submit)
        if (ok) {
            FileLogger.i(TAG, "向 $tabId 发送输入: $input")
            var elapsed = 0L
            while (elapsed < START_CAPTURE_MS) {
                delay(START_POLL_INTERVAL_MS)
                elapsed += START_POLL_INTERVAL_MS
            }
            capturedDeltaResult(tabId, note)
        } else {
            val exists = sessionManager.listTabs().any { it.id == tabId }
            if (exists) {
                ToolResult.Error("终端 $tabId 已结束，不再活跃，无法发送命令。如需执行新命令请用 start 新建终端", "TERMINAL_NOT_ACTIVE")
            } else {
                ToolResult.Error("未找到终端标签: $tabId", "TERMINAL_NOT_FOUND")
            }
        }
    }

    /** 向指定终端发送预定义快捷键/控制字符。TerminalSessionManager 需主线程。 */
    private suspend fun sendKey(args: Map<String, JsonElement>, context: AgentContext?): ToolResult = withContext(Dispatchers.Main) {
        val tabId = args["tab_id"]?.asPlainString()
            ?: return@withContext ToolResult.Error("key 操作缺少必需参数: tab_id")
        val key = args["key"]?.asPlainString()
            ?: return@withContext ToolResult.Error("key 操作缺少必需参数: key")
        val normalized = normalizeKey(key)
        val note = ownershipNote(tabId, context)
        val ok = when (normalized) {
            "ctrl+c" -> sessionManager.writeBytesToTab(tabId, 0x03)
            "ctrl+d" -> sessionManager.writeBytesToTab(tabId, 0x04)
            "ctrl+z" -> sessionManager.writeBytesToTab(tabId, 0x1A)
            "ctrl+l" -> sessionManager.writeBytesToTab(tabId, 0x0C)
            "ctrl+u" -> sessionManager.writeBytesToTab(tabId, 0x15)
            "ctrl+w" -> sessionManager.writeBytesToTab(tabId, 0x17)
            "esc", "escape" -> sessionManager.writeBytesToTab(tabId, 0x1B)
            "tab" -> sessionManager.writeBytesToTab(tabId, 0x09)
            "enter", "return" -> sessionManager.writeBytesToTab(tabId, 0x0D)
            "up" -> sessionManager.writeToTab(tabId, "\u001B[A")
            "down" -> sessionManager.writeToTab(tabId, "\u001B[B")
            "right" -> sessionManager.writeToTab(tabId, "\u001B[C")
            "left" -> sessionManager.writeToTab(tabId, "\u001B[D")
            else -> return@withContext ToolResult.Error("不支持的快捷键: $key。支持：${SUPPORTED_KEYS.joinToString(", ")}")
        }
        if (ok) {
            FileLogger.i(TAG, "向 $tabId 发送快捷键: $normalized")
            val message = "已向终端标签 $tabId 发送快捷键 $normalized。可用 terminal(action=\"read\", tab_id=\"$tabId\") 查看结果。"
            ToolResult.Success(JsonPrimitive(if (note == null) message else "$note\n$message"))
        } else {
            val exists = sessionManager.listTabs().any { it.id == tabId }
            if (exists) {
                ToolResult.Error("终端 $tabId 已结束，不再活跃，无法发送快捷键", "TERMINAL_NOT_ACTIVE")
            } else {
                ToolResult.Error("未找到终端标签: $tabId", "TERMINAL_NOT_FOUND")
            }
        }
    }

    private fun ownershipNote(tabId: String, context: AgentContext?): String? {
        val tab = sessionManager.listTabs().firstOrNull { it.id == tabId } ?: return null
        return ownershipNote(tab, context)
    }

    private fun ownershipNote(tab: TabInfo, context: AgentContext?): String? {
        val source = tab.sourceSessionId
        val caller = context?.sessionId
        val reasons = buildList {
            when {
                tab.ownerPluginId != null -> add("插件标签")
                tab.createdByAgent == false && !tab.isBackground && source.isNullOrBlank() -> add("用户交互标签（非 AI 创建）")
                !source.isNullOrBlank() && !caller.isNullOrBlank() && source != caller -> add("由其他会话创建")
                tab.createdByAgent == true && source.isNullOrBlank() -> add("AI 创建，来源会话未知")
            }
            if (workspaceMismatch(tab, context)) add("绑定的工作区 ${tab.workspacePath} 与当前会话工作区 ${context?.projectRoot} 不同")
        }
        return if (reasons.isEmpty()) null else "注意：标签 ${tab.id}：${reasons.joinToString("；")}。"
    }

    /** 标签绑定的工作区与发起会话当前工作区是否不同。 */
    private fun workspaceMismatch(
        tab: TabInfo,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): Boolean {
        val bound = tab.workspacePath?.takeIf { it.isNotBlank() } ?: return false
        val current = context?.projectRoot?.takeIf { it.isNotBlank() } ?: return false
        return bound != current
    }

    /**
     * 标签绑定工作区与当前会话不一致时的提醒。
     *
     * proot 挂载参数写死在进程 argv 里：标签起来之后再切工作区，标签不会跟着走，
     * 往里面发命令仍落在启动时那个仓库。
     */
    private fun mismatchNote(
        tabId: String,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): String? {
        val tab = sessionManager.listTabs().firstOrNull { it.id == tabId } ?: return null
        if (!workspaceMismatch(tab, context)) return null
        return "注意：标签 $tabId 绑定的工作区是 ${tab.workspacePath}，与当前会话工作区 ${context?.projectRoot} 不同；" +
            "该标签里的命令仍落在它自己那个工作区，需要在本会话工作区操作请用 start 新建标签。"
    }

    /** 读取终端输出；省略 tab_id 则列出所有标签。默认只回自上次返回之后的新增内容。TerminalSessionManager 需主线程。 */
    private suspend fun read(
        args: Map<String, JsonElement>,
        context: com.aharou.feature.agent.domain.model.AgentContext?
    ): ToolResult = withContext(Dispatchers.Main) {
        val tabId = args["tab_id"]?.asPlainString()
        if (tabId.isNullOrBlank()) {
            val list = sessionManager.listTabs()
            outputCursor.retainOnly(list.map { it.id }.toSet())
            if (list.isEmpty()) return@withContext ToolResult.Success(JsonPrimitive("当前没有任何终端标签。"))
            val text = list.joinToString("\n") {
                val state = if (it.running) "运行中" else "已结束"
                val kind = if (it.isBackground) "后台" else "交互"
                val mark = if (workspaceMismatch(it, context)) "  [绑定的是别的工作区：${it.workspacePath}]" else ""
                "${it.id}  [$kind/$state]  ${it.title}" + (it.command?.let { c -> "  ($c)" } ?: "") + mark
            }
            return@withContext ToolResult.Success(JsonPrimitive(text))
        }
        val full = args["full"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        // 先编译正则：非法时直接回错，不必先把输出取出来。
        val filter = args["filter"]?.asPlainString()?.trim()?.takeIf { it.isNotEmpty() }
        val regex = if (filter == null) {
            null
        } else {
            try {
                Regex(filter)
            } catch (e: Exception) {
                return@withContext ToolResult.Error(
                    "filter 不是合法的正则表达式：${e.message ?: filter}（Java 语法，区分大小写，可加 (?i) 忽略大小写）",
                    "INVALID_REGEX"
                )
            }
        }
        val output = sessionManager.getTabOutput(tabId) ?: run {
            outputCursor.clear(tabId)
            return@withContext ToolResult.Error("未找到终端标签: $tabId")
        }
        // 默认只回增量；full 回看整段历史，同时把游标推到末尾（下次仍只报新增）。
        val fresh = if (full) {
            outputCursor.mark(tabId, output)
            output
        } else {
            outputCursor.advance(tabId, output)
        }
        FileLogger.v(
            TAG,
            "读取 $tabId 输出 ${output.length} 字符（full=$full, filter=$filter），本次返回 ${fresh.length} 字符"
        )
        // 顺序要紧：先筛本次返回的内容、再拼 mismatchNote。note 里带工作区路径，先进正文的话
        // filter 会命中那些路径行（甚至为它们凭空造出“匹配”），也会让“共 N 行”失真。
        val body = when {
            fresh.isEmpty() -> if (full) {
                "终端 $tabId 当前没有任何输出。"
            } else {
                "自上次读取后 $tabId 没有新的输出（当前共 ${output.lineSequence().count()} 行）；需要完整历史用 full=true。"
            }
            regex == null -> fresh
            else -> {
                val matched = filterOutputLines(fresh, regex)
                if (matched.isEmpty()) {
                    "没有匹配 $filter 的行（本次新增共 ${fresh.lineSequence().count()} 行）。"
                } else {
                    matched.joinToString("\n")
                }
            }
        }
        val note = mismatchNote(tabId, context)
        if (note == null) ToolResult.Success(JsonPrimitive(body))
        else ToolResult.Success(JsonPrimitive("$note\n\n$body"))
    }

    /**
     * 关闭终端标签：tab_ids 与 tab_id 合并去重后逐个关闭。
     *
     * 批量时逐个汇报：关掉的列在「已关闭」、不存在的列在「未找到」，调用方据此看出哪个 id 写错了。
     * TerminalSessionManager 需主线程。
     */
    private suspend fun close(args: Map<String, JsonElement>, context: AgentContext?): ToolResult = withContext(Dispatchers.Main) {
        val ids = (parseTabIds(args["tab_ids"]) + parseTabIds(args["tab_id"])).distinct()
        if (ids.isEmpty()) {
            return@withContext ToolResult.Error(
                "close 操作缺少必需参数: tab_id 或 tab_ids",
                "MISSING_TAB_ID"
            )
        }
        val tabs = sessionManager.listTabs().associateBy { it.id }
        val closed = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val notes = mutableListOf<String>()
        ids.forEach { id ->
            val note = tabs[id]?.let { ownershipNote(it, context) }
            if (sessionManager.closeTab(id)) {
                if (note != null) notes += note
                // 标签 id 会被后续 start 复用，不清游标就会把上一个标签的内容当成“已读”而少报输出。
                outputCursor.clear(id)
                closed += id
                FileLogger.i(TAG, "关闭终端标签: $id")
            } else {
                outputCursor.clear(id)
                missing += id
            }
        }
        when {
            closed.isEmpty() -> ToolResult.Error(
                "未找到终端标签: ${missing.joinToString("、")}",
                "TERMINAL_NOT_FOUND"
            )
            else -> ToolResult.Success(JsonPrimitive(buildString {
                notes.forEach { appendLine(it) }
                if (closed.size == 1 && missing.isEmpty()) {
                    append("已关闭终端标签 ${closed.first()}。")
                } else {
                    append("已关闭终端标签：${closed.joinToString("、")}。")
                    if (missing.isNotEmpty()) append("未找到：${missing.joinToString("、")}。")
                }
            }))
        }
    }

    private fun normalizeKey(key: String): String =
        key.trim().lowercase().replace(" ", "").replace("_", "+").replace("-", "+")

    /** start 的结果：新标签的整段输出都是本次产生的，全量返回并把游标推到末尾。 */
    private fun capturedFullResult(tabId: String, actionLabel: String): ToolResult {
        val tab = sessionManager.listTabs().firstOrNull { it.id == tabId }
            ?: return ToolResult.Error("未找到终端标签: $tabId")
        val rawOutput = sessionManager.getTabOutput(tabId) ?: ""
        outputCursor.mark(tabId, rawOutput)
        FileLogger.v(
            TAG,
            "$actionLabel 捕获 tab=$tabId running=${tab.running} 输出 ${rawOutput.length} 字符"
        )
        return ToolResult.Success(
            JsonObject(
                mapOf(
                    "tab_id" to JsonPrimitive(tabId),
                    "running" to JsonPrimitive(tab.running),
                    "output" to JsonPrimitive(rawOutput)
                )
            )
        )
    }

    /** send 的结果：只回这次发送后新增的输出，整段 transcript 不再重复回放给模型。 */
    private fun capturedDeltaResult(tabId: String, note: String?): ToolResult {
        val tab = sessionManager.listTabs().firstOrNull { it.id == tabId }
            ?: return ToolResult.Error("未找到终端标签: $tabId")
        val rawOutput = sessionManager.getTabOutput(tabId) ?: ""
        val delta = outputCursor.advance(tabId, rawOutput)
        FileLogger.v(
            TAG,
            "send 捕获 tab=$tabId running=${tab.running} 输出 ${rawOutput.length} 字符，新增 ${delta.length} 字符"
        )
        return ToolResult.Success(JsonObject(buildMap {
            put("tab_id", JsonPrimitive(tabId))
            put("running", JsonPrimitive(tab.running))
            put("output", JsonPrimitive(delta))
            if (note != null) put("note", JsonPrimitive(note))
        }))
    }
}
