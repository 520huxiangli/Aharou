package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.ocr.TesseractOcrEngine
import com.aharou.feature.agent.domain.prompt.SystemPromptProvider
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.presentation.AgentAttachment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 从 [StatefulAgentWorkflow] 抽出的自包含逻辑：不吃工作流状态、纯输入到输出。
 * 抽出来是为了给那个文件腾出行数预算，行为与原来逐字一致。
 */

/** 采样循环检测的候选单元长度：先是短单元（同一句话反复），再是长单元（整段思考重来）。 */
private val LOOP_UNIT_CANDIDATES = (2..16) + listOf(32, 64, 128, 256, 512)

/** 长单元判为循环所需的「重复总量」下限（字符）：正常输出不会把上千字符原文重来一遍。 */
private const val LOOP_MIN_REPEATED_CHARS = 1024

/**
 * 采样循环检测：模型偶尔会连续吐出同一片段（思考里尤其常见，一句话重复几十遍）。
 * 命中时返回重复起点的下标，调用方截断到该处只保留第一次；未命中返回 -1。
 * 单元长度下限 2、连续重复下限 20 次，避免把 `---` 分隔符或少量重复误判成循环。
 */
internal fun samplingLoopStart(text: CharSequence, minRepeat: Int = 20, maxUnit: Int = 16): Int {
    val len = text.length
    for (unit in LOOP_UNIT_CANDIDATES) {
        // 短单元沿用「连续重复 ≥ minRepeat 次」；长单元改用「重复总量」定门槛——上下文过长时
        // 模型会把整段思考重来（单元几十上百字符），只查到 maxUnit 就永远判不出来，界面上表现
        // 为「一直在思考」。长单元要重复到相当体量才算循环，免得误伤正常的结构化输出。
        val repeats = if (unit <= maxUnit) minRepeat else maxOf(3, LOOP_MIN_REPEATED_CHARS / unit)
        val need = unit * repeats
        if (len < need) continue
        val end = len
        // 单元内全是同一个字符时不算重复：`--------`、`====` 这类分隔线和表格线
        // 满足任意 unit 的周期条件，不排除会被误判成循环。
        if ((1 until unit).none { text[end - unit] != text[end - unit + it] }) continue
        var repeated = true
        var i = 1
        while (repeated && i < repeats) {
            var j = 0
            while (j < unit) {
                if (text[end - unit + j] != text[end - unit * (i + 1) + j]) {
                    repeated = false
                    break
                }
                j++
            }
            i++
        }
        if (repeated) {
            // 尾部窗口只够证明「重复了 repeats 次」，前面往往还连着更多次；
            // 向前回溯到周期真正的起点，只留第一次。
            var start = end - unit
            while (start - unit >= 0) {
                var same = true
                for (k in 0 until unit) {
                    if (text[start - unit + k] != text[start + k]) {
                        same = false
                        break
                    }
                }
                if (!same) break
                start -= unit
            }
            return start + unit
        }
    }
    return -1
}

/**
 * 采样循环命中后的收尾：把累积文本截到首次出现处，并向 UI 报一条命中事件。
 * 放在这里而不是 [StatefulAgentWorkflow] 里，是为了不动那个文件的行数预算。
 */
internal suspend fun cutSamplingLoop(
    text: StringBuilder,
    loopStart: Int,
    inReasoning: Boolean,
    emit: suspend (AgentEvent) -> Unit,
) {
    text.setLength(loopStart)
    emit(AgentEvent.SamplingLoopDetected(inReasoning = inReasoning))
}

/**
 * 当会话所属工作区与 [McpManager] 当前活动工作区不同时，把工具列表里的 MCP 工具替换成会话所属工作区的那一套。
 * 同工作区或未注入 [mcpManager] 时原样返回，零额外开销。
 */
internal suspend fun resolveWorkspaceScopedTools(
    baseTools: List<AgentTool>,
    workspacePath: String?,
    definition: AgentDefinition?,
    mcpManager: McpManager?,
    toolRegistry: ToolRegistry,
): List<AgentTool> {
    val ws = workspacePath?.trim().orEmpty()
    if (ws.isEmpty() || mcpManager == null || ws == mcpManager.activeWorkspacePath) return baseTools
    val nonMcp = baseTools.filterNot { it.name.startsWith("mcp__") }
    val rawMcp = mcpManager.getToolsForWorkspace(ws).map { toolRegistry.wrapTool(it) }
    val filteredMcp = if (definition != null) {
        val allowed = definition.filterToolNames(rawMcp.map { it.name }).toSet()
        rawMcp.filter { it.name in allowed }
    } else {
        rawMcp
    }
    return (nonMcp + filteredMcp).sortedBy { it.name }
}

/** 发送前按模型能力处理图片：能看图就原样发；不能看时改用本地 OCR 把图转成文字塞回去。 */
internal suspend fun sanitizeImagesForModel(
    messages: List<AgentMessage>,
    supportsVision: Boolean,
    ocrEnabled: Boolean,
    ocrEngine: TesseractOcrEngine,
): List<AgentMessage> {
    if (supportsVision) return messages
    return messages.map { msg ->
        when (msg) {
            is AgentMessage.UserMessage ->
                if (msg.images.isEmpty()) msg
                else msg.copy(
                    images = emptyList(),
                    content = appendOcrText(
                        msg.content,
                        if (ocrEnabled) describeImages(msg.images, ocrEngine) else "",
                        "图片已省略：当前模型不支持图片输入"
                    )
                )
            is AgentMessage.ToolResultMessage ->
                if (msg.images.isEmpty()) msg
                else msg.copy(
                    images = emptyList(),
                    modelResult = appendOcrText(
                        msg.modelResult ?: msg.result,
                        if (ocrEnabled) describeImages(msg.images, ocrEngine) else "",
                        null
                    )
                )
            is AgentMessage.AssistantMessage -> msg
        }
    }
}

private suspend fun describeImages(images: List<AgentImage>, ocrEngine: TesseractOcrEngine): String =
    images.mapIndexedNotNull { index, image ->
        val text = ocrEngine.recognize(image) ?: return@mapIndexedNotNull null
        val label = if (images.size == 1) "图片文字" else "图片 ${index + 1} 文字"
        "[$label]\n$text"
    }.joinToString("\n\n")

private fun appendOcrText(original: String, ocrText: String, emptyHint: String?): String = when {
    ocrText.isNotBlank() -> if (original.isBlank()) ocrText else "$original\n\n$ocrText"
    emptyHint != null -> original.ifBlank { "（$emptyHint）" }
    else -> original
}

internal fun checkPlanModeTransition(
    toolCall: ToolCall,
    isError: Boolean,
    currentContext: AgentContext,
): Pair<AgentContext, Boolean> {
    if (toolCall.name == "planMode" && !isError) {
        val action = (toolCall.arguments["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
            ?: toolCall.arguments["action"]?.toString()?.replace("\"", "")?.trim()?.lowercase()
        when (action) {
            // 进入 PLAN 时记住当前模式；退出时恢复到它（AUTO→PLAN 的规划往返结束后回到 AUTO 而非 BUILD）。
            "enter" -> if (currentContext.mode != AgentMode.PLAN) {
                return currentContext.copy(mode = AgentMode.PLAN, modeBeforePlan = currentContext.mode) to true
            }
            "exit" -> if (currentContext.mode == AgentMode.PLAN) {
                return currentContext.copy(mode = currentContext.modeBeforePlan ?: AgentMode.BUILD) to true
            }
        }
    }
    return currentContext to false
}

internal fun formatModeReminder(
    mode: AgentMode,
    promptProvider: SystemPromptProvider,
    planFile: String,
    autoFile: String,
    leadingComment: Regex,
    projectRoot: String? = null,
): String? {
    val file = when (mode) {
        AgentMode.PLAN -> planFile
        AgentMode.AUTO -> autoFile
        AgentMode.BUILD -> return null
    }
    return promptProvider.resolvePrompt(file, projectRoot).replace(leadingComment, "").trim()
        .takeIf { it.isNotEmpty() }?.let { "【模式提醒】$it" }
}

internal fun formatModeSwitchNotice(
    mode: AgentMode,
    promptProvider: SystemPromptProvider,
    planFile: String,
    leadingComment: Regex,
    external: Boolean = false,
    projectRoot: String? = null,
): String = when (mode) {
    AgentMode.PLAN -> promptProvider.resolvePrompt(planFile, projectRoot).replace(leadingComment, "").trim()
        .takeIf { it.isNotEmpty() }?.let { "\n\n$it" }.orEmpty()
    AgentMode.BUILD -> if (external) {
        "\n\n【模式切换】用户已将模式切换为 BUILD（构建）模式，可以正常执行写操作。"
    } else {
        "\n\n【模式切换】计划已获用户批准，你已切换到 BUILD（构建）模式，可以开始执行计划。"
    }
    AgentMode.AUTO -> if (external) {
        "\n\n【模式切换】用户已将模式切换为 AUTO（自动）模式。"
    } else {
        "\n\n【模式切换】计划已获用户批准，你已恢复到 AUTO（自动）模式，可以开始执行计划（工具调用将自动放行）。"
    }
}

/** 从 sendFile 工具结果的 `files` 数组提取文件卡片元数据（任一文件缺关键字段则整体返回空）。 */
internal fun extractFileAttachments(result: ToolResult): List<AgentAttachment> {
    val data = (result as? ToolResult.Success)?.data as? JsonObject ?: return emptyList()
    val files = data["files"] as? JsonArray ?: return emptyList()
    val attachments = files.mapNotNull { elem ->
        val obj = elem as? JsonObject ?: return@mapNotNull null
        val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val localPath = obj["local_path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: path.substringAfterLast('/')
        val mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
        AgentAttachment(
            fileName = name,
            containerPath = path,
            localPath = localPath,
            mimeType = mimeType,
            sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
            isImage = obj["is_image"]?.jsonPrimitive?.booleanOrNull ?: mimeType.startsWith("image/")
        )
    }
    return if (attachments.size == files.size) attachments else emptyList()
}

/** 从回传给模型的 sendFile 结果中剥离宿主本地路径（模型只应看到容器路径）。 */
internal fun stripLocalPathFromAttachments(result: ToolResult): ToolResult {
    val success = result as? ToolResult.Success ?: return result
    val data = success.data as? JsonObject ?: return result
    val strippedFiles = (data["files"] as? JsonArray)?.map { elem ->
        val obj = elem as? JsonObject ?: return@map elem
        JsonObject(obj.toMutableMap().apply { remove("local_path") })
    } ?: return result
    val strippedData = data.toMutableMap().apply {
        this["files"] = JsonArray(strippedFiles)
        this["files_attached"] = JsonPrimitive(true)
    }
    return ToolResult.Success(JsonObject(strippedData))
}
