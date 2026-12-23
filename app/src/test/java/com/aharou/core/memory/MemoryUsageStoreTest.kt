package com.aharou.core.memory

import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryUsageStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun restrictedAndInlineUseSurviveReopenWithoutRaisingReadCount() {
        val archive = mockk<AharouMemoryStore>()
        every { archive.dir } returns temp.root
        val store = MemoryUsageStore(archive)
        store.touch(listOf("PROJECT:a" to "item"))
        store.touch(listOf("GLOBAL" to "item"), inline = true)
        val reopened = MemoryUsageStore(archive)
        assertTrue(reopened.lastUsedAt("PROJECT:a", "item") > 0L)
        assertTrue(reopened.lastUsedAt("GLOBAL", "item") > 0L)
        assertEquals(0L, reopened.lastUsedAt("PROJECT:b", "item"))
        assertEquals(0, reopened.useCount("PROJECT:a", "item"))
        assertEquals(0, reopened.useCount("GLOBAL", "item"))
    }
}
