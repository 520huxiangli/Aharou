package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity

internal fun nextVariantIndex(existing: List<Int>): Int = (existing.maxOrNull() ?: 0) + 1

/**
 * 变体选择：同一 [AgentMessageEntity.variantGroupId] 的多个版本只渲染选中的那一个，
 * 其余整组留在库里（供 ‹ n/N › 左右切换）不占时间线。
 *
 * 渲染位置取该组在时间线上的**最后一条**：重新生成后新版本追加在末尾，故选中任一版本都落在
 * 同一条用户消息之后——否则切回旧版本会把它渲染到用户消息前面。
 *
 * 放在单独文件是因为 `AIAgentViewModel` 顶在行数基线上，这段是纯函数、不依赖任何状态。
 */
internal fun applyVariantSelection(
    entities: List<AgentMessageEntity>,
    selections: Map<String, Int>
): List<AgentUIMessage> {
    if (entities.none { it.variantGroupId != null }) return entities.map { it.toUIMessage() }
    val groupIndices = HashMap<String, List<Int>>()
    val groupLastPosition = HashMap<String, Int>()
    entities.forEachIndexed { index, entity ->
        val group = entity.variantGroupId ?: return@forEachIndexed
        groupLastPosition[group] = index
        val indices = groupIndices[group]
        groupIndices[group] = when {
            indices == null -> listOf(entity.variantIndex)
            entity.variantIndex in indices -> indices
            else -> (indices + entity.variantIndex).sorted()
        }
    }
    val result = ArrayList<AgentUIMessage>(entities.size)
    val emitted = HashSet<String>()
    entities.forEachIndexed { index, entity ->
        val group = entity.variantGroupId
        if (group == null) {
            result += entity.toUIMessage()
            return@forEachIndexed
        }
        if (group in emitted || groupLastPosition[group] != index) return@forEachIndexed
        emitted += group
        val indices = groupIndices[group].orEmpty().ifEmpty { listOf(0) }
        val position = (selections[group] ?: (indices.size - 1)).coerceIn(0, indices.size - 1)
        entities.asSequence()
            .filter { it.variantGroupId == group && it.variantIndex == indices[position] }
            .forEach { result += it.toUIMessage().copy(variantIndex = position, variantCount = indices.size) }
    }
    return result
}
