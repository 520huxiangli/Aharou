package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * 工具参数预检（纯函数，只读工具定义里的 `parameters`）。
 *
 * 目的：模型给出缺必填参数的调用时，不要先弹一次授权、执行了才失败——在权限评估之前就回一条
 * 模型看得懂的错误。校验数据全部来自 [AgentTool.parameters] 的 `required` 标记，不另维护一份清单。
 */
internal object ToolArgumentPrecheck {

    const val ERROR_CODE = "INVALID_ARGS"

    /**
     * 少数「空串本身就是合法值」的参数，不能按「空 = 缺失」拦。
     *
     * writeFile 的 content 允许为空串：创建空文件是正常操作；若一并拦掉，模型就只能绕道命令去 `: > file`。
     */
    private val BLANK_ALLOWED: Map<String, Set<String>> = mapOf(
        "writeFile" to setOf("content")
    )

    /** 返回 callId → 错误说明；只包含预检不通过的调用。工具定义里没有的工具不在这里判（交给权限层回「不可用」）。 */
    fun invalidCalls(calls: List<ToolCall>, toolsByName: Map<String, AgentTool>): Map<String, String> {
        if (calls.isEmpty()) return emptyMap()
        val invalid = LinkedHashMap<String, String>()
        calls.forEach { call ->
            val tool = toolsByName[call.name] ?: return@forEach
            val problem = validate(call, tool) ?: return@forEach
            invalid[call.id] = problem
        }
        return invalid
    }

    /**
     * 预检并当场回结果：不弹授权、不执行，直接发一条失败的 [AgentEvent.ToolCallFinished]，
     * 返回可直接并入 `rejectedToolResults` 的批结果（按 callId 索引）。
     */
    suspend fun rejectInvalid(
        calls: List<ToolCall>,
        toolsByName: Map<String, AgentTool>,
        argsPreviews: Map<String, String>,
        emit: suspend (AgentEvent) -> Unit,
        toErrorText: (ToolCall, String) -> String
    ): Map<String, StatefulAgentWorkflow.ToolBatchResult> {
        val invalid = invalidCalls(calls, toolsByName)
        if (invalid.isEmpty()) return emptyMap()
        val rejected = LinkedHashMap<String, StatefulAgentWorkflow.ToolBatchResult>(invalid.size)
        calls.forEach { call ->
            val problem = invalid[call.id] ?: return@forEach
            val result = toErrorText(call, problem)
            emit(AgentEvent.ToolCallFinished(call.id, call.name, result, true, argsPreviews[call.id]))
            rejected[call.id] = StatefulAgentWorkflow.ToolBatchResult(call.id, call.name, result, true)
        }
        return rejected
    }

    private fun validate(call: ToolCall, tool: AgentTool): String? {
        val blankAllowed = BLANK_ALLOWED[call.name].orEmpty()
        val missing = tool.parameters.values
            .filter { p ->
                p.required && isMissing(call.arguments[p.name], p.name in blankAllowed, p.allowEmptyArray)
            }
        if (missing.isEmpty()) return tool.argumentError(call.arguments)
        val names = missing.joinToString("、") { it.name }
        val scope = if (blankAllowed.isEmpty()) "" else "（${blankAllowed.joinToString("、")} 允许空串）"
        return "参数预检未通过：「${call.name}」缺少必填参数 $names$scope。本条调用未执行，也未请求授权；补齐参数后重发即可。"
    }

    private fun isMissing(value: JsonElement?, blankAllowed: Boolean, allowEmptyArray: Boolean): Boolean = when (value) {
        null -> true
        is JsonNull -> true
        is JsonArray -> value.isEmpty() && !allowEmptyArray
        is JsonPrimitive -> value.isString && value.content.isBlank() && !blankAllowed
        else -> false
    }
}
