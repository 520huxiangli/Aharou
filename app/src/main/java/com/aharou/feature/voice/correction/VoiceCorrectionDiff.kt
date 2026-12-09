package com.aharou.feature.voice.correction

/**
 * 纠错前后的文本差分：既判断「改动是不是太大」（模型改写而非纠错），也抽出可学习的替换对。
 *
 * 只在字符层对齐。按词对齐会在「改一个字导致分词变化」时散架：
 * 「张山说」与「张三说」分词结果不同，丢进按词比较的算法会得到 2 对 1 的替换，
 * 再被「一对一」的过滤丢掉，摘要就空了。字符层对齐后再把改动扩到词边界，
 * 学到的对才是「张山→张三」而不是「山→三」。
 */
object VoiceCorrectionDiff {

    /** 超过这个长度不做对齐：O(n²) 的动态规划表会吃掉几十兆内存。 */
    private const val MAX_ALIGN_CHARS = 600

    /**
     * 改动了多少：编辑距离除以较长一侧的编辑单元数。
     *
     * 编辑单元是「一个汉字/符号算一个，一串 ASCII 字母数字算一个」：
     * 按原始字符算会把「看看遗穴→看看Issue」判成改了 5/7，超过阈值被丢掉；
     * 而它其实只换了一个英文词。
     */
    fun changeRatio(from: String, to: String): Double {
        val a = editUnits(from)
        val b = editUnits(to)
        if (a.isEmpty() && b.isEmpty()) return 0.0
        return levenshtein(a, b).toDouble() / maxOf(a.size, b.size, 1).toDouble()
    }

    fun editUnits(text: String): List<String> {
        val units = ArrayList<String>(text.length)
        val word = StringBuilder()
        for (c in text) {
            if (c.isAsciiWordChar()) {
                word.append(c)
                continue
            }
            if (word.isNotEmpty()) {
                units.add(word.toString())
                word.setLength(0)
            }
            units.add(c.toString())
        }
        if (word.isNotEmpty()) units.add(word.toString())
        return units
    }

    /** 抽出替换对。纯插入/删除不携带「听错」信息，不进结果。 */
    fun pairs(from: String, to: String): List<CorrectionPair> {
        if (from.isEmpty() || to.isEmpty() || from == to) return emptyList()
        if (maxOf(from.length, to.length) > MAX_ALIGN_CHARS) return emptyList()

        val a = from.map { it.toString() }
        val b = to.map { it.toString() }
        val spans = wordSpans(from)
        val out = mutableListOf<CorrectionPair>()
        var ai = 0
        var bi = 0

        for (op in align(a, b)) {
            when (op.kind) {
                OpKind.EQUAL -> {
                    ai += op.oldLen
                    bi += op.newLen
                }
                OpKind.DELETE -> ai += op.oldLen
                OpKind.INSERT -> bi += op.newLen
                OpKind.REPLACE -> {
                    val oldStart = ai
                    val oldEnd = ai + op.oldLen
                    var lo = oldStart
                    var hi = oldEnd
                    spanAt(spans, oldStart)?.let { lo = minOf(lo, it.first) }
                    if (oldEnd > oldStart) spanAt(spans, oldEnd - 1)?.let { hi = maxOf(hi, it.second) }
                    lo = safeBoundary(from, lo)
                    hi = safeBoundary(from, hi)
                    // 单字替换在中文里多半是「少听/听错一个字」，单字对本身太泛（如「山→三」），
                    // 向词首补一个字：山→三 学成 张山→张三。
                    if (oldEnd - oldStart == 1 && from[oldStart].isCjk()) {
                        when {
                            lo > 0 && from[lo - 1].isCjk() -> lo -= 1
                            hi < from.length && from[hi].isCjk() -> hi += 1
                        }
                    }
                    // 新的一侧按同样的字数向两边铺开：补齐的字来自「相同」段，两边逐字一致。
                    val newStart = (bi - (oldStart - lo)).coerceAtLeast(0)
                    val newEnd = (bi + op.newLen + (hi - oldEnd)).coerceAtMost(to.length)
                    if (hi > lo && newEnd > newStart) {
                        val before = from.substring(lo, hi)
                        val after = to.substring(newStart, newEnd)
                        if (before != after) out.add(CorrectionPair(before, after))
                    }
                    ai = oldEnd
                    bi += op.newLen
                }
            }
        }
        return out
    }

    /** 供审查与日志看的摘要；为空表示没有可读的替换对。 */
    fun summary(pairs: List<CorrectionPair>): String = pairs.joinToString("，") { "${it.from}→${it.to}" }

    // ---- 对齐 ----

    private enum class OpKind { EQUAL, DELETE, INSERT, REPLACE }

    private class Op(val kind: OpKind, val oldLen: Int, val newLen: Int)

    /** LCS 回溯。连续的删/插合并成一次替换，避免把「换一个词」拆成两条。 */
    private fun align(a: List<String>, b: List<String>): List<Op> {
        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[i] == b[j]) {
                    lcs[i + 1][j + 1] + 1
                } else {
                    maxOf(lcs[i + 1][j], lcs[i][j + 1])
                }
            }
        }

        val raw = mutableListOf<Op>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> {
                    raw.add(Op(OpKind.EQUAL, 1, 1))
                    i++
                    j++
                }
                lcs[i + 1][j] >= lcs[i][j + 1] -> {
                    raw.add(Op(OpKind.DELETE, 1, 0))
                    i++
                }
                else -> {
                    raw.add(Op(OpKind.INSERT, 0, 1))
                    j++
                }
            }
        }
        while (i < n) {
            raw.add(Op(OpKind.DELETE, 1, 0))
            i++
        }
        while (j < m) {
            raw.add(Op(OpKind.INSERT, 0, 1))
            j++
        }
        return mergeChanges(raw)
    }

    private fun mergeChanges(raw: List<Op>): List<Op> {
        val out = mutableListOf<Op>()
        var oldRun = 0
        var newRun = 0
        fun flush() {
            if (oldRun == 0 && newRun == 0) return
            val kind = when {
                oldRun > 0 && newRun > 0 -> OpKind.REPLACE
                oldRun > 0 -> OpKind.DELETE
                else -> OpKind.INSERT
            }
            out.add(Op(kind, oldRun, newRun))
            oldRun = 0
            newRun = 0
        }
        for (op in raw) {
            if (op.kind == OpKind.EQUAL) {
                flush()
                out.add(op)
            } else {
                oldRun += op.oldLen
                newRun += op.newLen
            }
        }
        flush()
        return out
    }

    private fun wordSpans(text: String): List<Pair<Int, Int>> {
        val spans = ArrayList<Pair<Int, Int>>(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i].isAsciiWordChar()) {
                val start = i
                while (i < text.length && text[i].isAsciiWordChar()) i++
                spans.add(start to i)
            } else {
                spans.add(i to i + 1)
                i++
            }
        }
        return spans
    }

    private fun spanAt(spans: List<Pair<Int, Int>>, index: Int): Pair<Int, Int>? =
        spans.firstOrNull { index >= it.first && index < it.second }

    /** 别把代理对（emoji 之类）从中间劈开。 */
    private fun safeBoundary(text: String, index: Int): Int {
        var i = index
        if (i in 1 until text.length && text[i].isLowSurrogate()) i--
        return i
    }

    private fun levenshtein(a: List<String>, b: List<String>): Int {
        if (a.isEmpty()) return b.size
        if (b.isEmpty()) return a.size
        var previous = IntArray(b.size + 1) { it }
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            current[0] = i
            for (j in 1..b.size) {
                current[j] = minOf(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.size]
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '-' || this == '.'

    private fun Char.isCjk(): Boolean = this in '\u4e00'..'\u9fff'
}
