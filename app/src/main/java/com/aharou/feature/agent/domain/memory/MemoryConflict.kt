package com.aharou.feature.agent.domain.memory

import java.security.MessageDigest

/**
 * 跨设备同步冲突里「这一份属于哪一边」。
 *
 * 冲突时本机版本被保留、远端版本另存进 archive/，两边都会被打上 `pending: true`，
 * 但它们对使用者的含义完全相反：本机那份仍在生效，归档那份只是留档。渲染与界面都要能分清，
 * 否则一次同步就能把一条常驻红线降级成「不得当作既定事实」而没人发现。
 *
 * 写入方（[MemorySyncManager] 往 description 追的冲突说明）与识别方共用这里同一份文案，
 * 避免两处各写一句、改了一边就认不出来。
 */
internal enum class MemoryConflictSide(val counterpart: String) {
    /** 本机正在生效的那份：仓库工作树副本与本机原件都归这一类。 */
    LOCAL("远端版本"),

    /** 远端版本另存出来的那份（只在 archive/ 里），只是留档、不参与生效。 */
    REMOTE("本机版本");

    internal val markerSuffix: String get() = "，与${counterpart}冲突]"

    /** 写进 description 的冲突说明；日期只为让人看出冲突是哪天发生的。 */
    internal fun marker(date: String): String = "[待确认 $date$markerSuffix"

    companion object {
        internal val trailingMarker = Regex("\\s*\\[待确认 \\d{4}-\\d{2}-\\d{2}，与(?:本机|远端)版本冲突\\]\\s*$")

        /**
         * 从 description 认回冲突属于哪一侧。
         *
         * 带收尾的 `]` 一起匹配：正文里顺口提到「与远端版本冲突」不该被当成标记。
         * 认不出（用户改过描述、或摘要被截断）时返回 null，退回普通待确认的处理。
         */
        internal fun fromDescription(description: String): MemoryConflictSide? =
            MemoryConflictSide.entries.firstOrNull { description.contains(it.markerSuffix) }
    }
}

/** 本机仍在生效的冲突；[Memory.pending] 一起判，调用点不必各写一次。 */
internal fun isLocalSideConflict(memory: Memory): Boolean =
    memory.pending && MemoryConflictSide.fromDescription(memory.description) == MemoryConflictSide.LOCAL

// 版本相同只能说明没有并发编辑，不能证明模型没有删改旧约定。
internal fun Memory.canAppendAutomatically(merged: String): Boolean {
    val original = content.trim()
    return !pending && !avoid && !isCoreArchiveName(name) && version.isNotBlank() &&
        original.isNotEmpty() && merged.trim().startsWith("$original\n")
}

/** 重放时同内容可能已被人工确认，不能再用旧候选给它补 pending 或替换关键词。 */
internal fun MemoryRepository.pendingName(
    name: String,
    content: String,
    target: Memory,
    projectRoot: String?
): String? {
    if (target.content.trim() == content.trim()) return null
    if (!target.name.equals(name, ignoreCase = true)) {
        val occupied = findMemory(name, projectRoot, target.scope) ?: return name
        if (occupied.content.trim() == content.trim()) return null
    }
    val hash = MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8))
        .take(6).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val base = "${name}_pending_$hash"
    var candidate = base
    var suffix = 0
    while (true) {
        val occupied = findMemory(candidate, projectRoot, target.scope) ?: return candidate
        if (occupied.content.trim() == content.trim()) return null
        candidate = "${base}_${++suffix}"
    }
}
