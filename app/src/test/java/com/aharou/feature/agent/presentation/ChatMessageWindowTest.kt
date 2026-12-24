package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.dao.ChatVariantVersion
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.session.ChatCursor
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageWindowTest {
    @Test
    fun searchAndBothDirectionsUseBoundedPagesEvenForEqualTimestamps() = runBlocking {
        val store = mockk<MessagePersistenceUseCase>()
        val rows = (0..2000).map {
            AgentMessageEntity(it.toString().padStart(4, '0'), "s", MessageRole.USER.name, "row $it", 10L)
        }
        every { store.chatChanges() } returns flowOf(setOf("agent_messages"))
        coEvery { store.restoreAll(any()) } answers { firstArg<List<AgentMessageEntity>>() }
        coEvery { store.chatRows("s", any(), any(), any(), any()) } answers {
            val cursor = arg<ChatCursor?>(1)
            val newer = arg<Boolean>(2)
            val inclusive = arg<Boolean>(3)
            val limit = arg<Int>(4)
            check(limit <= 31)
            when {
                cursor == null -> rows.asReversed()
                newer -> rows.filter { it.id > cursor.id || (inclusive && it.id == cursor.id) }
                else -> rows.filter { it.id < cursor.id }.asReversed()
            }.take(limit)
        }
        val window = ChatMessageWindow(MutableStateFlow("s"), store, MutableStateFlow(emptyMap()))
        val state = window.state(this)
        try {
            withTimeout(5000) {
                assertEquals("2000", state.first { it.loaded }.messages.last().id)
                window.open(ChatSearchHit("s", "", "0100", "", 10L))
                val hit = state.first { it.windowAnchorId == "0100" }
                assertEquals(1, hit.messages.count { it.id == "0100" })
                assertTrue(hit.hasMore && hit.hasNewer)
                window.page(hit, false)
                window.page(hit, false)
                val older = state.first { it.windowId != hit.windowId }
                assertEquals(hit.windowId + 1, older.windowId)
                assertTrue(older.messages.first().id < hit.messages.first().id)
                window.page(older, true)
                val newer = state.first { it.windowId != older.windowId }
                assertTrue(newer.messages.last().id > older.messages.last().id)
                window.latest()
                val tail = state.first { it.windowAnchorId == null }
                assertFalse(tail.hasNewer)
                assertEquals("2000", tail.messages.last().id)
            }
        } finally {
            coroutineContext.cancelChildren()
        }
        Unit
    }

    @Test
    fun newerPageUsesDatabaseBoundaryNotVariantDisplayOrder() = runBlocking {
        val store = mockk<MessagePersistenceUseCase>()
        val rows = (0..200).map { i ->
            val id = i.toString().padStart(3, '0')
            AgentMessageEntity(id, "s", MessageRole.ASSISTANT.name, "row $i", i.toLong()).let {
                when (i) {
                    10 -> it.copy(variantGroupId = "G", variantIndex = 1)
                    80 -> it.copy(variantGroupId = "G", variantIndex = 0)
                    else -> it
                }
            }
        }
        every { store.chatChanges() } returns flowOf(setOf("agent_messages"))
        coEvery { store.restoreAll(any()) } answers { firstArg<List<AgentMessageEntity>>() }
        coEvery { store.chatRows("s", any(), any(), any(), any()) } answers {
            val cursor = arg<ChatCursor?>(1)
            val newer = arg<Boolean>(2)
            val inclusive = arg<Boolean>(3)
            val limit = arg<Int>(4)
            when {
                cursor == null -> rows.asReversed()
                newer -> rows.filter {
                    it.timestamp > cursor.timestamp ||
                        (it.timestamp == cursor.timestamp && (it.id > cursor.id || (inclusive && it.id == cursor.id)))
                }
                else -> rows.filter {
                    it.timestamp < cursor.timestamp || (it.timestamp == cursor.timestamp && it.id < cursor.id)
                }.asReversed()
            }.take(limit)
        }
        coEvery { store.chatVersions("s", any()) } returns mapOf(
            "G" to listOf(ChatVariantVersion("G", 0, 80L), ChatVariantVersion("G", 1, 10L))
        )
        val window = ChatMessageWindow(MutableStateFlow("s"), store, MutableStateFlow(emptyMap()))
        val state = window.state(this)
        try {
            withTimeout(5000) {
                window.open(ChatSearchHit("s", "", "030", "", 30L))
                val hit = state.first { it.windowAnchorId == "030" }
                assertEquals("010", hit.messages.last().id)
                assertEquals("059", hit.newerRowId)
                window.page(hit, true)
                val next = state.first { it.windowId != hit.windowId }
                // 080 是未选中的旧版本，向后补到 090 才有 30 条可见消息。
                assertEquals("090", next.newerRowId)
                val newerIds = next.messages.map { it.id }.filter { it > "059" }
                assertEquals(30, newerIds.size)
                assertFalse("080" in newerIds)
                assertTrue(next.messages.any { it.id == "060" })
                assertFalse(next.messages.any { it.id == "010" })
                assertTrue(next.messages.none { msg -> next.messages.count { it.id == msg.id } > 1 })
            }
        } finally {
            coroutineContext.cancelChildren()
        }
        Unit
    }
}
