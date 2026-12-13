package com.aharou.feature.agent.domain.tool.file

import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun parseReadRanges(raw: String): List<IntRange>? {
    val ranges = raw.split(',').map { part ->
        val first = part.substringBefore('-').trim().toIntOrNull() ?: return null
        val last = part.substringAfter('-').trim().toIntOrNull() ?: return null
        if (first < 1 || last < first) return null
        first..last
    }.sortedBy { it.first }
    val merged = mutableListOf<IntRange>()
    for (range in ranges) {
        val previous = merged.lastOrNull()
        if (previous != null && range.first - 1 <= previous.last) {
            merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
        } else merged.add(range)
    }
    return merged
}

internal fun readRanges(lines: Sequence<String>, ranges: List<IntRange>, maxLines: Int, maxBytes: Int): ToolResult {
    val deadline = System.currentTimeMillis() + FILE_TOOL_TIMEOUT_MS
    val text = StringBuilder()
    var index = 0
    var count = 0
    var remaining = maxBytes
    var resumeAt = 0
    for ((i, line) in lines.withIndex()) {
        if (System.currentTimeMillis() > deadline) return ToolResult.Error("readFile: ranges", "TIMEOUT")
        val number = i + 1
        if (index >= ranges.size || resumeAt != 0 || number < ranges[index].first) continue
        val prefix = "$number:"
        val available = remaining - prefix.length - if (count == 0) 0 else 1
        val bytes = if (line.length > available) Int.MAX_VALUE else line.toByteArray().size
        if (count >= maxLines || bytes > available) {
            resumeAt = number
            continue
        }
        if (count > 0) text.append('\n')
        text.append(prefix).append(line)
        remaining = available - bytes
        count++
        if (number == ranges[index].last) index++
    }
    if (count == 0 && resumeAt > 0) return ToolResult.Error("start_line=$resumeAt end_line=$resumeAt", "LINE_TOO_LONG")
    return ToolResult.Success(buildJsonObject {
        put("content", text.toString())
        put("read_lines", count)
        put("truncated", resumeAt != 0)
        if (resumeAt != 0) put("next_start_line", resumeAt)
    })
}
