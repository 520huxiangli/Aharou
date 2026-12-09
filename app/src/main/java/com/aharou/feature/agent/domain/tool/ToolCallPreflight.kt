package com.aharou.feature.agent.domain.tool

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 工具调用参数预检：在权限评估之前，用工具自己的 [AgentTool.parameters] 检查必填项。
 *
 * 目的：模型偶尔会漏填必填项，或把参数写成空串；参数 JSON 解析失败时也会被回退成空对象
 * （见 `parseToolArguments`）。这类调用必然失败，但以前会先弹一次审批，用户放行后才由工具报错。
 * 预检把它变成一条直接回给模型的错误结果（走与权限拒绝相同的 tool 结果通道），不弹审批、不执行。
 *
 * 只判「必填项在不在 / 是不是空字符串」：类型、枚举、路径合法性交给工具自己判。
 * 在 schema 之上再抄一套校验只会与真实执行语义漂移。MCP 等外部工具的 [AgentTool.parameters]
 * 恒为空（真实 schema 在服务端），这里自然跳过。
 */
internal object ToolCallPreflight {

    /**
     * 不参与预检的 (工具名 -> 参数名)：这些字段缺失或为空都是**合法输入**，工具自己按空值语义执行。
     * 只有确认会误伤合法调用时才登记，并写清原因。
     */
    private val NOT_PREFLIGHTED: Map<String, Set<String>> = mapOf(
        // 空 content 就是「写一个空文件 / 清空已有文件」；缺参时 writeFile 同样按 "" 处理。
        "writeFile" to setOf("content"),
        // new_string 是 edits 数组元素里的字段（顶层参数只有 path / edits），由 editFile 自己校验：
        // 空 new_string 表示删除匹配内容。登记在这里是为了说明预检不碰数组内部，只认顶层 required。
        "editFile" to setOf("new_string"),
    )

    data class Failure(val message: String, val code: String)

    /** 预检失败返回一条给模型看的错误；通过返回 null。 */
    fun validate(tool: AgentTool, args: Map<String, JsonElement>): Failure? {
        val required = tool.parameters.filterValues { it.required }.keys
        if (required.isEmpty()) return null
        val missing = required.filter { name ->
            if (name in NOT_PREFLIGHTED[tool.name].orEmpty()) return@filter false
            val value = args[name]
            when {
                // 缺键与显式 null 都算缺失（模型两种写法都出现过）。
                value == null || value is JsonNull -> true
                // 只拒绝真正的空串 ""，不 trim：old_string = "  "（匹配连续空格）是合法输入。
                value is JsonPrimitive -> value.isString && value.content.isEmpty()
                else -> false
            }
        }
        if (missing.isEmpty()) return null
        return Failure(
            "参数缺失或为空：${missing.joinToString("、")}。请按 ${tool.name} 的参数说明补齐后再调用。",
            "MISSING_ARGS"
        )
    }
}
