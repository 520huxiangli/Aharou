package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 命令的读写范围不确定，必须与前后文件操作及其它命令保序；后台命令只等工具返回，不等进程退出。
 * 同路径只读和不同路径的操作仍可并行。
 */
internal class BatchToolOrdering(
    /** 参与依赖的调用结束（含失败与重复跳过）即放行。 */
    val writeSignals: Array<CompletableDeferred<Unit>?>,
    /** 只依赖前序调用，避免循环等待。 */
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
    private val COMMAND_TOOLS = setOf("Bash", "terminal")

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
            val name = call.name
            if (name !in WRITER_TOOLS && name !in READER_TOOLS && name !in COMMAND_TOOLS) return@forEachIndexed
            writeSignals[index] = CompletableDeferred()
            waitsForWrites[index] = buildList {
                for (before in 0 until index) {
                    val signal = writeSignals[before] ?: continue
                    val prior = toolCalls[before].name
                    if (name in COMMAND_TOOLS || prior in COMMAND_TOOLS) {
                        add(signal)
                    } else if (name in WRITER_TOOLS || prior in WRITER_TOOLS) {
                        val path = pathKeys[index]
                        val previous = pathKeys[before]
                        // list/search 的 args 不一定有可提取的单一路径，不能当作无依赖。
                        if (path == null || previous == null || path == previous ||
                            path.startsWith("$previous/") || previous.startsWith("$path/")) add(signal)
                    }
                }
            }
        }
        return BatchToolOrdering(writeSignals, waitsForWrites)
    }

    private fun ToolCall.batchPath(normalizePath: (String) -> String?): String? =
        (arguments["path"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { normalizePath(raw) }.getOrNull() }
}
