package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.dao.ChatVariantVersion
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.session.ChatCursor
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

private const val SIDE = 30

internal class ChatMessageWindow(
    private val session: StateFlow<String?>,
    private val store: MessagePersistenceUseCase,
    private val selections: StateFlow<Map<String, Int>>,
) {
    private data class Request(
        val sessionId: String? = null,
        val anchor: ChatCursor? = null,
        val version: Long = 0,
        val searchSelections: Map<String, Int>? = null,
        val includeAnchor: Boolean = false,
    )

    private val request = MutableStateFlow(Request())

    fun open(hit: ChatSearchHit) {
        request.update {
            Request(hit.sessionId, ChatCursor(hit.timestamp, hit.messageId), it.version + 1, selections.value, includeAnchor = true)
        }
    }

    fun latest() {
        request.update { Request(session.value, version = it.version + 1) }
    }

    fun page(state: ChatMessagesState, newer: Boolean) {
        val id = state.sessionId ?: return
        if (id != session.value || !state.loaded || (if (newer) !state.hasNewer else !state.hasMore)) return
        val time = if (newer) state.newerRowTime else state.olderRowTime
        val rowId = if (newer) state.newerRowId else state.olderRowId
        if (time == null || rowId == null) return
        request.update { old ->
            if (old.version != state.windowId) old
            else Request(id, ChatCursor(time, rowId), old.version + 1)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun state(scope: CoroutineScope): StateFlow<ChatMessagesState> =
        combine(session, request, selections) { id, target, selected ->
            val bound = if (target.sessionId == id) target else Request(id, version = target.version)
            bound to selected
        }.flatMapLatest { (target, selected) ->
            val id = target.sessionId
            if (id == null) flowOf(ChatMessagesState(null, emptyList(), false))
            else store.chatChanges().conflate().map { read(id, target, selected) }
        }.flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), ChatMessagesState(null, emptyList(), false))

    private suspend fun read(id: String, target: Request, selected: Map<String, Int>): ChatMessagesState {
        val versions = mutableMapOf<String, List<ChatVariantVersion>>()
        val display = selected.toMutableMap()
        val anchor = target.anchor
        // 空助手行和未选中的版本可能占满整页。推进原始游标，不把这些行留在界面窗口里。
        suspend fun side(newer: Boolean): List<AgentMessageEntity> {
            var cursor = anchor
            var inclusive = newer && target.includeAnchor
            val visible = mutableListOf<AgentMessageEntity>()
            while (visible.size <= SIDE) {
                currentCoroutineContext().ensureActive()
                val rows = store.chatRows(id, cursor, newer, inclusive, SIDE + 1)
                if (rows.isEmpty()) break
                val groups = rows.mapNotNull { it.variantGroupId }.distinct().filterNot(versions::containsKey)
                if (groups.isNotEmpty()) versions.putAll(store.chatVersions(id, groups))
                for (row in rows) {
                    val group = row.variantGroupId
                    val entries = group?.let(versions::get)
                    if (group != null && !entries.isNullOrEmpty()) {
                        // 搜索命中的旧回复仅临时展示，不切换模型的回放版本。
                        if (row.id == anchor?.id && target.searchSelections != null &&
                            selected[group] == target.searchSelections[group]) {
                            val position = entries.indexOfFirst { it.variantIndex == row.variantIndex }
                            if (position >= 0) display[group] = position
                        }
                        val position = selectedVariantPosition(entries, display[group])
                        if (entries[position].variantIndex != row.variantIndex) continue
                    }
                    if (row.role == MessageRole.ASSISTANT.name && !row.content.hasVisibleContent() &&
                        row.reasoning.isNullOrEmpty() && row.attachmentsJson.isNullOrBlank()) continue
                    visible.add(row)
                    if (visible.size > SIDE) break
                }
                if (rows.size <= SIDE) break
                cursor = rows.last().let { ChatCursor(it.timestamp, it.id) }
                inclusive = false
            }
            return visible
        }
        val right = if (anchor == null) emptyList() else side(true)
        val left = side(false)
        val leftShown = left.take(SIDE)
        val rightShown = right.take(SIDE)
        val rows = leftShown.asReversed() + rightShown
        val olderRow = leftShown.lastOrNull()
        val newerRow = rightShown.lastOrNull() ?: leftShown.firstOrNull()
        val messages = applyVariantSelection(store.restoreAll(rows), display, versions)
        return ChatMessagesState(
            sessionId = id, messages = messages, loaded = true, hasMore = left.size > SIDE,
            hasNewer = right.size > SIDE, limit = if (anchor == null) SIDE else SIDE * 2,
            windowAnchorId = anchor?.id, windowId = target.version,
            olderRowTime = olderRow?.timestamp, olderRowId = olderRow?.id,
            newerRowTime = newerRow?.timestamp, newerRowId = newerRow?.id,
        )
    }
}
