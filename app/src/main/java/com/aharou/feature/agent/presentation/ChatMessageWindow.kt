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

/** 往上补历史时上限的递增步长，与旧版按比例递增的口径一致。 */
private fun nextTailLimit(limit: Int): Int = limit + (limit / 2).coerceIn(SIDE, SIDE * 3)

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
        /** 锚定在最新消息时，从尾部往前读多少条（往上翻一页就递增）。 */
        val tailLimit: Int = SIDE,
        /** 锚定在搜索命中时，命中两侧各自往前、往后读多少条（只增不减，不切窗口）。 */
        val anchorLeftLimit: Int = SIDE,
        val anchorRightLimit: Int = SIDE,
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
        request.update { old ->
            if (old.version != state.windowId) return@update old
            // 初始 Request 的 sessionId 还是 null：copy 不写回去会被 combine 重新绑定，
            // 刚涨上去的 limit 也被重置回默认 30。
            if (old.anchor == null) {
                // 尾部窗口只往历史方向增长：锚定在最新消息，滚回底部直接滑回，不切中段窗口。
                if (newer) old
                else old.copy(sessionId = id, version = old.version + 1, tailLimit = nextTailLimit(old.tailLimit))
            } else if (newer) {
                // 锚定在搜索命中的窗口只扩大两侧上限，锚点不动，浏览中不会来回切窗口。
                old.copy(sessionId = id, version = old.version + 1, anchorRightLimit = nextTailLimit(old.anchorRightLimit))
            } else {
                old.copy(sessionId = id, version = old.version + 1, anchorLeftLimit = nextTailLimit(old.anchorLeftLimit))
            }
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
        suspend fun side(newer: Boolean, size: Int = SIDE): List<AgentMessageEntity> {
            var cursor = anchor
            var inclusive = newer && target.includeAnchor
            val visible = mutableListOf<AgentMessageEntity>()
            while (visible.size <= size) {
                currentCoroutineContext().ensureActive()
                val rows = store.chatRows(id, cursor, newer, inclusive, size + 1)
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
                    if (visible.size > size) break
                }
                if (rows.size <= size) break
                cursor = rows.last().let { ChatCursor(it.timestamp, it.id) }
                inclusive = false
            }
            return visible
        }
        val tailLimit = target.tailLimit.coerceAtLeast(SIDE)
        val leftLimit = if (anchor == null) tailLimit else target.anchorLeftLimit.coerceAtLeast(SIDE)
        val rightLimit = target.anchorRightLimit.coerceAtLeast(SIDE)
        val right = if (anchor == null) emptyList() else side(true, rightLimit)
        val left = side(false, leftLimit)
        val leftShown = left.take(leftLimit)
        val rightShown = right.take(rightLimit)
        val rows = leftShown.asReversed() + rightShown
        val olderRow = leftShown.lastOrNull()
        val newerRow = rightShown.lastOrNull() ?: leftShown.firstOrNull()
        val messages = applyVariantSelection(store.restoreAll(rows), display, versions)
        return ChatMessagesState(
            sessionId = id, messages = messages, loaded = true, hasMore = left.size > leftLimit,
            hasNewer = right.size > rightLimit, limit = if (anchor == null) tailLimit else leftLimit + rightLimit,
            windowAnchorId = anchor?.id, windowId = target.version,
            olderRowTime = olderRow?.timestamp, olderRowId = olderRow?.id,
            newerRowTime = newerRow?.timestamp, newerRowId = newerRow?.id,
        )
    }
}
