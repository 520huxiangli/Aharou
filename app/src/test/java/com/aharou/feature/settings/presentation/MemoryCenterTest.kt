package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.domain.memory.Memory
import com.aharou.feature.agent.domain.memory.MemoryConflictSide
import com.aharou.feature.agent.domain.memory.MemoryScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MemoryCenterTest {
    private val original = Memory(
        name = "alpha", description = "摘要", content = "首行\n正文", scope = MemoryScope.GLOBAL,
        keywords = listOf("Beta"), version = "v1",
    )
    private val other = original.copy(scope = MemoryScope.PROJECT, content = "另一范围")
    private val candidate = original.copy(name = "new", pending = true, keywords = listOf("conflict:alpha"))
    private fun page(vararg entries: Memory) = MemoryPage(MemoryScope.GLOBAL, null, entries.toList())

    @Test fun `匹配四个字段且不泄漏其他范围`() = runBlocking {
        val page = page(original, other)
        for (term in listOf(" ALPhA ", "摘要", "beta", "正文", "")) {
            assertEquals(listOf(original), page.search(term, MemoryFilter.ALL))
        }
        assertEquals(emptyList<Memory>(), page.search("另一范围", MemoryFilter.ALL))
    }

    @Test fun `待确认和冲突可与搜索叠加且不靠相似名称猜配`() = runBlocking {
        val unrelated = candidate.copy(name = "alpha_pending_abc", keywords = emptyList())
        val local = unrelated.copy(name = "local", description = MemoryConflictSide.LOCAL.marker("2026-01-01"))
        val page = page(original, unrelated, candidate, local)
        assertEquals(3, page.pendingCount)
        assertEquals(2, page.conflictCount)
        assertEquals(listOf(unrelated, candidate, local), page.search("", MemoryFilter.PENDING))
        assertEquals(listOf(candidate, local), page.search("", MemoryFilter.CONFLICT))
        assertEquals(listOf(candidate), page.search("new", MemoryFilter.CONFLICT))
        assertNull(page.counterpart(unrelated))
        assertNull(page.counterpart(local))
        assertSame(original, page.counterpart(candidate))
    }

    @Test fun `只关联唯一明确的同区条目`() {
        assertNull(page(other, candidate).counterpart(candidate))
        assertNull(page(original, original.copy(version = "v2"), candidate).counterpart(candidate))
        val ambiguous = candidate.copy(keywords = listOf("conflict:alpha", "conflict:another"))
        assertNull(page(original, ambiguous).counterpart(ambiguous))
        val self = candidate.copy(keywords = listOf("conflict:new", "conflict:alpha"))
        assertNull(page(original, self).counterpart(self))
        assertNull(page(original, candidate).counterpart(candidate.copy(pending = false)))
    }

    @Test fun `点击结果核对范围和版本`() {
        val page = page(original, other)
        assertNull(page.resolve(other))
        assertNull(page.resolve(original.copy(version = "v2")))
        assertSame(original, page.resolve(original.copy()))
    }
}
