package com.aharou.feature.agent.domain.tool.editor

import com.aharou.feature.agent.domain.tool.editor.EditFileTool.Edit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

private fun JsonElement?.textValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun parseFileEdits(args: Map<String, JsonElement>): List<Edit>? {
    if ("patch" in args) {
        if ("edits" in args) return null
        return parsePatch(args["patch"].textValue() ?: return null, args["path"].textValue() ?: return null)
    }
    val array = args["edits"] as? JsonArray ?: return null
    if (array.isEmpty()) return null
    // 不能跳过坏条目，也不能把漏填替换文本当成删除。
    return array.map { element ->
        val obj = element as? JsonObject ?: return null
        val old = obj["old_string"].textValue() ?: return null
        val new = obj["new_string"].textValue() ?: return null
        val all = if ("replace_all" in obj) {
            (obj["replace_all"] as? JsonPrimitive)?.booleanOrNull ?: return null
        } else false
        Edit(old, new, all)
    }
}

private fun parsePatch(raw: String, path: String): List<Edit>? {
    val lines = raw.replace("\r\n", "\n").removeSuffix("\n").split('\n')
    val wrapped = lines.first() == "*** Begin Patch"
    if (wrapped && (lines.getOrNull(1) != "*** Update File: $path" || lines.last() != "*** End Patch")) return null
    var index = if (wrapped) 2 else 0
    val end = if (wrapped) lines.lastIndex else lines.size
    val edits = mutableListOf<Edit>()
    while (index < end) {
        if (lines[index++] != "@@") return null
        val before = mutableListOf<String>()
        val after = mutableListOf<String>()
        while (index < end && lines[index] != "@@") {
            val line = lines[index++]
            when (line.firstOrNull()) {
                ' ' -> { before.add(line.drop(1)); after.add(line.drop(1)) }
                '-' -> before.add(line.drop(1))
                '+' -> after.add(line.drop(1))
                else -> return null
            }
        }
        val old = before.joinToString("\n")
        val new = after.joinToString("\n")
        // 空行和删行语义不同，单独改成空行需再带一行上下文。
        if (old.isEmpty() || old == new || (new.isEmpty() && after.isNotEmpty())) return null
        edits.add(Edit(old, new, replaceAll = false, wholeLines = true))
    }
    return edits.takeIf { it.isNotEmpty() }
}

internal fun editLineHint(content: String, expected: String): String {
    val probe = expected.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
    val candidates = content.lineSequence().withIndex().filter { it.value.trim() == probe }
        .take(4).map { it.index + 1 }.joinToString(",")
    return if (candidates.isEmpty()) "" else "; candidate_lines=$candidates"
}

internal fun editMatchLines(content: String, matches: List<Pair<Int, Int>>): String {
    var offset = 0
    var line = 1
    return matches.take(4).joinToString(",", prefix = "; matched_lines=") { (start, _) ->
        while (offset < start) if (content[offset++] == '\n') line++
        line.toString()
    }
}
