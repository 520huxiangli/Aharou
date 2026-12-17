package com.aharou.feature.agent.domain.rule

/** 只比对最终会生效的正文。允许跨文件归并，不能用整理说明代替实际步骤。 */
internal object RuleOperationRetention {
    private val fence = Regex("^(`{3,}|~{3,})")
    private val step = Regex("""^(?:\d+[.)、）]|[（(]\d+[）)]|第[一二三四五六七八九十\d]+步)\s*\S""")
    private val inlineCode = Regex("(?<!`)`+[^`]+`+")
    private val pathOrOption = Regex(
        """(?:~|\.{1,2})/\S|(?:^|[\s(（:：=\"'])/[^/\s]|[\w.-]/[\w.-]|(?:^|\s)--?[a-zA-Z]|\b[A-Z_][A-Z_0-9]*=\S"""
    )
    private val command = Regex(
        """^(?:[$%]\s+|(?:#\s+)?(?:cd|git|bash|sh|python3?|node|npm|make|gradle|adb|ssh|scp|rsync|curl|docker|kubectl)\s+)"""
    )

    fun preserves(original: RuleSnapshot, proposed: RuleSnapshot): Boolean {
        val required = operations(original)
        return required.isEmpty() || operations(proposed).containsAll(required)
    }

    private fun operations(snapshot: RuleSnapshot): Set<String> = buildSet {
        for (file in snapshot.files.keys) {
            val lines = snapshot.text(file).lines()
            var index = 0
            while (index < lines.size) {
                val start = index
                val line = lines[index++].trim()
                val marker = fence.find(line)?.value
                when {
                    marker != null -> {
                        // 围栏内保留缩进、参数和执行顺序，短围栏不能提前截断示例。
                        while (index < lines.size) {
                            val end = lines[index++].trim()
                            if (end.length >= marker.length && end.all { it == marker.first() }) break
                        }
                        add(lines.subList(start, index).joinToString("\n").trim())
                    }
                    line.endsWith('\\') -> {
                        // 续行里的位置参数可能没有路径或选项标记，须连同上一行一起保留。
                        while (index < lines.size && lines[index - 1].endsWith('\\')) index++
                        add(lines.subList(start, index).joinToString("\n").trim())
                    }
                    step.containsMatchIn(line) -> {
                        val procedure = mutableListOf(line)
                        while (index < lines.size) {
                            val next = lines[index].trim()
                            if (next.isNotEmpty() && !step.containsMatchIn(next)) break
                            if (next.isNotEmpty()) procedure.add(next)
                            index++
                        }
                        add(procedure.joinToString("\n"))
                    }
                    else -> {
                        // 同一行的操作按顺序保留，避免先后颠倒仍通过集合比对。
                        val sequence = inlineCode.findAll(line).joinToString("\n") { it.value }
                        if (sequence.isNotEmpty()) add(sequence)
                        val prose = inlineCode.replace(line, " ")
                        if (pathOrOption.containsMatchIn(prose) || command.containsMatchIn(prose)) add(line)
                    }
                }
            }
        }
    }
}
