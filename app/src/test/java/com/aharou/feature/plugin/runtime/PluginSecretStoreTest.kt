package com.aharou.feature.plugin.runtime

import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginManager
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginSecretStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val pluginId = "example"
    private val file get() = File(temp.root, "$pluginId.json")

    private fun store(): PluginSecretStore {
        val plugin = mockk<InstalledPlugin>()
        every { plugin.id } returns pluginId
        every { plugin.isActive } returns true
        val manager = mockk<PluginManager>(relaxUnitFun = true)
        every { manager.plugins } returns MutableStateFlow(listOf(plugin))
        val cipher = object : PluginSecretCipher {
            override fun encrypt(plain: String) = plain.reversed()
            override fun decrypt(value: String) = value.reversed()
        }
        return PluginSecretStore(temp.root, manager, cipher)
    }

    private suspend fun expectStorageFailure(action: suspend () -> Unit) {
        try {
            action()
            error("expected STORAGE_FAILED")
        } catch (failure: PluginHostException) {
            assertEquals("STORAGE_FAILED", failure.code)
        }
    }

    @Test
    fun unreadableOrUnsupportedFilesRejectSetAndDeleteWithoutChangingBytes() = runTest {
        val store = store()
        for (raw in listOf(
            "", "{", "[]", "{}", """{"schema":1,"values":[]}""",
            """{"schema":2,"values":{"old":"value"}}""",
            """{"schema":1,"values":{"old":"value","bad key":"value"}}"""
        )) {
            file.writeText(raw)
            expectStorageFailure { store.set(pluginId, "new", "sample") }
            expectStorageFailure { store.delete(pluginId, "old") }
            assertEquals(raw, file.readText())
        }
    }

    @Test
    fun readFallbackDoesNotBecomeAWriteBaseAndRepairUnblocksWrites() = runTest {
        val store = store()
        file.writeText("{")
        assertTrue(store.list(pluginId).jsonObject.getValue("keys").jsonArray.isEmpty())
        assertEquals("", store.get(pluginId, "old").jsonObject.getValue("value").jsonPrimitive.content)
        expectStorageFailure { store.set(pluginId, "new", "sample") }
        file.writeText("""{"schema":1,"values":{"old":"value"}}""")
        store.set(pluginId, "new", "sample")
        assertEquals(2, store.list(pluginId).jsonObject.getValue("keys").jsonArray.size)
        assertEquals("sample", store.get(pluginId, "new").jsonObject.getValue("value").jsonPrimitive.content)
    }

    @Test
    fun missingFileOnlyCreatedBySet() = runTest {
        val store = store()
        store.delete(pluginId, "absent")
        assertFalse(file.exists())
        store.set(pluginId, "item", "sample")
        assertTrue(file.isFile)
        store.delete(pluginId, "item")
        assertTrue(store.list(pluginId).jsonObject.getValue("keys").jsonArray.isEmpty())
    }
}
