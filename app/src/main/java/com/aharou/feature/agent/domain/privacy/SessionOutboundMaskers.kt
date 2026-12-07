package com.aharou.feature.agent.domain.privacy

import com.aharou.core.privacy.OutboundMasker

/**
 * 会话级出站脱敏映射表与无串流增量还原器。
 *
 * [OutboundMasker] 内部有两份状态：
 * 1) `state`（真值 ↔ `{{SECRET_xxx}}` 映射字典，无锁不可变快照，跨轮必须保留，否则早期消息被上下文压缩/裁剪后无法回填）；
 * 2) `pending`（单份半截占位符尾巴缓冲，不能被正文流和思考流并发/交替共用，否则两个流会互相吞字串流）。
 *
 * 因此：
 * - [SessionOutboundMaskers] 按 `sessionId` 用有界 LRU 复用同一个 [OutboundMasker] 实例以保留跨轮字典；
 * - [OutboundStreamRestorer] 为单条流（正文或思考）各自维护独立的 `pending` 缓冲，仅借用会话 [OutboundMasker]
 *   做完整 `{{SECRET_xxx}}` 查表替换，完全不触碰共享实例的 `pending`，杜绝流间串包与并发竞争。
 */
internal class SessionOutboundMaskers(
    private val maxSessions: Int = MAX_ACTIVE_SESSIONS
) {
    private val lock = Any()
    private val bySession = object : LinkedHashMap<String, OutboundMasker>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OutboundMasker>?): Boolean =
            size > maxSessions
    }

    /**
     * 获取当前请求应使用的 [OutboundMasker]：
     * - [enabled] 为 false 时返回 null（零开销）；
     * - [sessionId] 非空时返回并刷新会话专属实例（跨轮共享映射表）；
     * - 无会话上下文时返回一次性新实例。
     */
    fun getOrNull(sessionId: String?, enabled: Boolean): OutboundMasker? {
        if (!enabled) return null
        val key = sessionId?.takeIf { it.isNotBlank() } ?: return OutboundMasker.create()
        return synchronized(lock) {
            bySession.getOrPut(key) { OutboundMasker.create() }
        }
    }

    companion object {
        const val MAX_ACTIVE_SESSIONS = 32
    }
}

/**
 * 单通道流式占位符还原器：正文流与思考流各持一个实例，共享底层会话 [masker] 的 token 字典。
 */
internal class OutboundStreamRestorer(
    private val masker: OutboundMasker?
) {
    private var pending: String = ""

    fun onDelta(delta: String): String {
        val m = masker ?: return delta
        if (pending.isEmpty() && delta.isEmpty()) return delta
        val combined = pending + delta
        // 只把完整的 {{SECRET_...}} 交给共享 masker 查表回填，完整占位符不会触发 masker 内部的尾巴驻留。
        val replaced = COMPLETE_PLACEHOLDER.replace(combined) { match ->
            m.restore(match.value)
        }
        val tailLength = partialTailLength(replaced)
        pending = if (tailLength > 0) replaced.takeLast(tailLength) else ""
        return if (tailLength > 0) replaced.dropLast(tailLength) else replaced
    }

    fun flush(): String {
        if (pending.isEmpty()) return ""
        val rest = pending
        pending = ""
        return rest
    }

    fun reset() {
        pending = ""
    }

    private fun partialTailLength(text: String): Int {
        val longest = PREFIX.length + MAX_ID_LENGTH + SUFFIX.length
        val from = maxOf(0, text.length - longest)
        for (i in from until text.length) {
            if (text[i] != '{') continue
            val tail = text.substring(i)
            if (COMPLETE_PLACEHOLDER.matches(tail)) continue
            if (isPlaceholderPrefix(tail)) return tail.length
        }
        return 0
    }

    private fun isPlaceholderPrefix(tail: String): Boolean {
        if (PREFIX.startsWith(tail)) return true
        if (!tail.startsWith(PREFIX)) return false
        var body = tail.substring(PREFIX.length)
        var braces = 0
        while (body.endsWith("}")) {
            body = body.dropLast(1)
            braces++
        }
        return braces <= SUFFIX.length &&
            body.length <= MAX_ID_LENGTH &&
            body.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }

    private companion object {
        const val PREFIX = "{{SECRET_"
        const val SUFFIX = "}}"
        const val MAX_ID_LENGTH = 16
        val COMPLETE_PLACEHOLDER = Regex("\\{\\{SECRET_([0-9a-fA-F]{8,16})\\}\\}")
    }
}
