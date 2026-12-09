package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 同一批工具调用里的「读等写」依赖计划。
 *
 * 模型常在同一个响应里先 writeFile/editFile 再 readFile 验证，并行的读会拿到旧内容。规则只覆盖这一种：
 * 同路径的读等它前面同路径的写完成；不同路径、写之间、以及其它工具照常并行，不做全局串行。
 */
internal class BatchToolOrdering(
    /** 每个写类调用一个信号，执行结束（含失败与重复跳过）即 complete；非写为 null。 */
    val writeSignals: Array<CompletableDeferred<Unit>?>,
    /** 每个读类调用要等的前序同路径写信号，按批内顺序排列。 */
    val waitsForWrites: Array<List<CompletableDeferred<Unit>>>
) {
    fun signal(index: Int): CompletableDeferred<Unit>? = writeSignals.getOrNull(index)

    suspend fun awaitWrites(index: Int) {
        waitsForWrites.getOrNull(index)?.forEach { it.await() }
    }

    /** 跑一个写类调用，无论成功、失败还是重复跳过都放行等它的读，避免异常把读卡死。 */
    suspend fun <T> trackWrite(index: Int, block: suspend () -> T): T =
        try {
            block()
        } finally {
            signal(index)?.complete(Unit)
        }
}

internal object BatchToolOrder {
    private val WRITER_TOOLS = setOf("writeFile", "editFile", "deleteFile", "delete")
    private val READER_TOOLS = setOf("readFile", "list", "search", "git_blame", "diagnostics")

    /**
     * @param normalizePath 把调用里的 raw path 归一成可比较的键（调用方用 FileAccessProvider.toDisplayPath，
     *   使 `~/workspace/a.kt`、`a.kt` 与绝对路径落到同一个键）；返回 null 表示没有可比较的路径。
     */
    fun plan(toolCalls: List<ToolCall>, normalizePath: (String) -> String?): BatchToolOrdering {
        val writeSignals = arrayOfNulls<CompletableDeferred<Unit>>(toolCalls.size)
        val waitsForWrites = Array(toolCalls.size) { emptyList<CompletableDeferred<Unit>>() }
        if (toolCalls.isEmpty()) return BatchToolOrdering(writeSignals, waitsForWrites)

        val pathKeys = toolCalls.map { call -> call.batchPath(normalizePath) }
        toolCalls.forEachIndexed { index, call ->
            if (call.name in WRITER_TOOLS) writeSignals[index] = CompletableDeferred()
        }
        toolCalls.forEachIndexed { index, call ->
            if (call.name !in READER_TOOLS) return@forEachIndexed
            val path = pathKeys[index] ?: return@forEachIndexed
            val deps = ArrayList<CompletableDeferred<Unit>>()
            for (before in 0 until index) {
                if (toolCalls[before].name in WRITER_TOOLS && pathKeys[before] == path) {
                    writeSignals[before]?.let { deps.add(it) }
                }
            }
            waitsForWrites[index] = deps
        }
        return BatchToolOrdering(writeSignals, waitsForWrites)
    }

    private fun ToolCall.batchPath(normalizePath: (String) -> String?): String? =
        (arguments["path"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { normalizePath(raw) }.getOrNull() }
}
