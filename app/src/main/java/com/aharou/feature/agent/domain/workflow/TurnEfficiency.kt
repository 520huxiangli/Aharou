package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.stripToolTitle
import kotlinx.serialization.json.JsonElement

/** 同参数重读只说明调用重复，不代表文件未变化。只记录数量，不把参数带入日志。 */
internal class TurnEfficiency {
    private val reads = mutableSetOf<Map<String, JsonElement>>()
    private var readCount = 0
    private var batchMs = 0L
    private var errors = 0
    private var batches = 0

    fun started(calls: List<ToolCall>) {
        for (call in calls) {
            if (call.name != "readFile") continue
            readCount++
            reads.add(stripToolTitle(call.arguments))
        }
    }

    fun finished(errorCount: Int, duration: Long) {
        batches++
        errors += errorCount
        batchMs += duration
    }

    fun fields(): Array<Pair<String, Any?>> = arrayOf(
        "readCalls" to readCount,
        "repeatReadCalls" to readCount - reads.size,
        "toolBatches" to batches,
        "toolBatchMs" to batchMs,
        "toolErrors" to errors
    )
}
