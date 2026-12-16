package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class VariantSelectionTest {
    @Test
    fun firstRegenerationShowsOneOfTwoAnswersAfterOriginalQuestion() {
        val question = AgentMessageEntity("q", "s", MessageRole.USER.name, "question", 1L)
        val old = AgentMessageEntity("a", "s", MessageRole.ASSISTANT.name, "old", 2L, variantGroupId = "a")
        val answer = old.copy(id = "b", content = "new", timestamp = 3L, variantIndex = nextVariantIndex(emptyList()))
        val rows = listOf(question, old, answer)
        val current = applyVariantSelection(rows, emptyMap())
        assertEquals(listOf("question", "new"), current.map { it.content })
        assertEquals(2, current.last().variantCount)
        assertEquals(listOf("question", "old"), applyVariantSelection(rows, mapOf("a" to 0)).map { it.content })
        assertEquals(4, nextVariantIndex(listOf(0, 3)))
    }
}
