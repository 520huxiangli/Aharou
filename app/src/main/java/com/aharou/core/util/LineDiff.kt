package com.aharou.core.util

/**
 * 行级文本差异（LCS）。用于把一次 edit_file 的 old_string→new_string 变更
 * 渲染成「+新增 / −删除 / 上下文」的差异视图，类似 Claude 的 diff 展示。
 *
 * 统一文本格式：每行第 0 列为标记位（`+` 新增 / `-` 删除 / ` ` 上下文），
 * 其余为原始行内容。这样即便代码本身以 +/- 开头也不会歧义——解析时只取首列作标记、
 * 其余 substring(1) 即原文。
 */
object LineDiff {

    enum class LineType { ADD, REMOVE, CONTEXT }

    data class DiffLine(val type: LineType, val text: String)

    /** 计算 [oldText] → [newText] 的行级差异。先剥离公共前后缀再对中间差异区间跑 LCS DP。 */
    fun diff(oldText: String, newText: String): List<DiffLine> {
        val a = oldText.split("\n")
        val b = newText.split("\n")
        val n = a.size
        val m = b.size

        var prefix = 0
        val minLen = minOf(n, m)
        while (prefix < minLen && a[prefix] == b[prefix]) prefix++

        var suffix = 0
        while (suffix < minLen - prefix && a[n - 1 - suffix] == b[m - 1 - suffix]) suffix++

        val out = ArrayList<DiffLine>(n + m)
        for (k in 0 until prefix) {
            out.add(DiffLine(LineType.CONTEXT, a[k]))
        }

        val midN = n - prefix - suffix
        val midM = m - prefix - suffix
        if (midN == 0) {
            for (k in 0 until midM) {
                out.add(DiffLine(LineType.ADD, b[prefix + k]))
            }
        } else if (midM == 0) {
            for (k in 0 until midN) {
                out.add(DiffLine(LineType.REMOVE, a[prefix + k]))
            }
        } else {
            // LCS 长度表：dp[i][j] = a[prefix+i..n-suffix) 与 b[prefix+j..m-suffix) 的最长公共子序列长度。
            val dp = Array(midN + 1) { IntArray(midM + 1) }
            for (i in midN - 1 downTo 0) {
                val ai = a[prefix + i]
                val row = dp[i]
                val nextRow = dp[i + 1]
                for (j in midM - 1 downTo 0) {
                    row[j] = if (ai == b[prefix + j]) {
                        nextRow[j + 1] + 1
                    } else {
                        maxOf(nextRow[j], row[j + 1])
                    }
                }
            }

            var i = 0
            var j = 0
            while (i < midN && j < midM) {
                when {
                    a[prefix + i] == b[prefix + j] -> { out.add(DiffLine(LineType.CONTEXT, a[prefix + i])); i++; j++ }
                    dp[i + 1][j] >= dp[i][j + 1] -> { out.add(DiffLine(LineType.REMOVE, a[prefix + i])); i++ }
                    else -> { out.add(DiffLine(LineType.ADD, b[prefix + j])); j++ }
                }
            }
            while (i < midN) { out.add(DiffLine(LineType.REMOVE, a[prefix + i])); i++ }
            while (j < midM) { out.add(DiffLine(LineType.ADD, b[prefix + j])); j++ }
        }

        for (k in 0 until suffix) {
            out.add(DiffLine(LineType.CONTEXT, a[n - suffix + k]))
        }
        return out
    }

    /** 渲染为统一文本：每行以 `+`/`-`/` ` 起头。 */
    fun toUnified(oldText: String, newText: String): String =
        diff(oldText, newText).joinToString("\n") { line ->
            when (line.type) {
                LineType.ADD -> "+${line.text}"
                LineType.REMOVE -> "-${line.text}"
                LineType.CONTEXT -> " ${line.text}"
            }
        }
}
