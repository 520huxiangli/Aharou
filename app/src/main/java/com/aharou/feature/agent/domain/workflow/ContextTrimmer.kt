package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage

/** 只裁发送投影，在用户消息处切开，避免把工具调用和结果拆散。 */
internal fun List<AgentMessage>.trimToRecentRounds(rounds: Int): List<AgentMessage> {
    if (rounds <= 0) return this
    val userIndexes = indices.filter { this[it] is AgentMessage.UserMessage }
    val excess = userIndexes.size - rounds
    if (excess <= 0) return this

    // 超限量向上对齐到完整批次，始终不超过用户上限；下一批装满前复用相同前缀。
    val batch = (rounds / 3).coerceAtLeast(1)
    val dropRounds = ((excess - 1) / batch + 1) * batch
    return subList(userIndexes[dropRounds], size)
}
