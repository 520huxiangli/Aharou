package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.dao.ChatVariantVersion
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity

internal fun nextVariantIndex(existing: List<Int>): Int = (existing.maxOrNull() ?: 0) + 1

internal fun selectedVariantPosition(versions: List<ChatVariantVersion>, selection: Int?): Int =
    (selection ?: versions.lastIndex).coerceIn(0, versions.lastIndex)

/** 跨页时版本号不能按本页重排；旧记录还可能把旧版回答排在原问题之前。 */
internal fun applyVariantSelection(
    entities: List<AgentMessageEntity>,
    selections: Map<String, Int>,
    versions: Map<String, List<ChatVariantVersion>> = emptyMap(),
): List<AgentUIMessage> {
    if (entities.none { it.variantGroupId != null }) return entities.map { it.toUIMessage() }
    val groups = entities.filter { it.variantGroupId != null }.groupBy { it.variantGroupId!! }
    val metadata = groups.mapValues { (group, members) ->
        versions[group] ?: members.groupBy { it.variantIndex }.toSortedMap().map { (index, rows) ->
            ChatVariantVersion(group, index, rows.maxOf { it.timestamp })
        }
    }
    val ends = metadata.mapValues { (_, entries) -> entries.maxOf { it.lastTime } }
    return buildList {
        for (entity in entities.sortedBy { ends[it.variantGroupId] ?: it.timestamp }) {
            val group = entity.variantGroupId
            if (group == null) {
                add(entity.toUIMessage())
                continue
            }
            val entries = metadata.getValue(group)
            val position = selectedVariantPosition(entries, selections[group])
            if (entity.variantIndex == entries[position].variantIndex) {
                add(entity.toUIMessage().copy(variantIndex = position, variantCount = entries.size))
            }
        }
    }
}
