package com.aharou.feature.proxy

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProxyScopeTest {
    private val profile = ProxyProfile("a", "A", false, revision = 1L)
    private val prefs = ProxyPreferences(profiles = listOf(profile), activeId = "a")

    @Test
    fun `默认只允许实际安装的当前应用`() {
        assertEquals(ProxyScope.APP, prefs.scope)
        for (suffix in listOf("", ".debug", ".beta")) {
            val installed = "com.aharou.agent$suffix"
            assertEquals(installed, prefs.scope.allowedApplication(installed))
        }
    }

    @Test
    fun `设备范围偏好经过序列化后不限制安装包`() {
        val preferences = prefs.copy(scope = ProxyScope.DEVICE)
        val restored = Json.decodeFromString<ProxyPreferences>(Json.encodeToString(preferences))
        assertEquals(ProxyScope.DEVICE, restored.scope)
        assertNull(restored.scope.allowedApplication("com.aharou.agent.debug"))
    }

    @Test
    fun `切换范围模式档案或刷新活动订阅要求重建`() {
        assertTrue(prefs.requiresRestart(prefs.copy(scope = ProxyScope.DEVICE)))
        assertTrue(prefs.requiresRestart(prefs.copy(mode = RoutingMode.GLOBAL)))
        assertTrue(prefs.requiresRestart(prefs.copy(mode = RoutingMode.DIRECT)))
        assertTrue(prefs.requiresRestart(prefs.copy(activeId = null)))
        val other = profile.copy(id = "b")
        val both = prefs.copy(profiles = listOf(profile, other))
        assertFalse(prefs.requiresRestart(both))
        assertTrue(prefs.requiresRestart(both.copy(activeId = "b")))
        assertTrue(prefs.requiresRestart(prefs.copy(profiles = listOf(profile.copy(revision = 2L)))))
    }

    @Test
    fun `节点选择和切回均可热更新但取消显式选择需恢复默认`() {
        val a = prefs.copy(profiles = listOf(profile.copy(selections = mapOf("GLOBAL" to "x"))))
        val b = prefs.copy(profiles = listOf(profile.copy(selections = mapOf("GLOBAL" to "y"))))
        assertFalse(prefs.requiresRestart(a))
        assertFalse(a.requiresRestart(b))
        assertFalse(b.requiresRestart(a))
        assertTrue(b.requiresRestart(prefs))
    }
}
