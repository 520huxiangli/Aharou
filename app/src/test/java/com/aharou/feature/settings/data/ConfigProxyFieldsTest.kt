package com.aharou.feature.settings.data

import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigProxyFieldsTest {

    @Test
    fun parsesWorkspaceAttachmentSource() {
        val input = proxyImportInput(
            ConfigValue.Obj(
                mapOf(
                    "name" to ConfigValue.Str("local-config"),
                    "path" to ConfigValue.Str("~/workspace/.aharou/attachments/config.yaml"),
                ),
            ),
        )

        assertEquals("local-config", input.name)
        assertEquals("~/workspace/.aharou/attachments/config.yaml", input.path)
        assertEquals(null, input.url)
    }

    @Test
    fun parsesSubscriptionSourceWithoutReadingNetwork() {
        val input = proxyImportInput(
            ConfigValue.Obj(
                mapOf(
                    "name" to ConfigValue.Str("remote-config"),
                    "url" to ConfigValue.Str("https://example.invalid/config.yaml"),
                ),
            ),
        )

        assertEquals("remote-config", input.name)
        assertEquals("https://example.invalid/config.yaml", input.url)
        assertEquals(null, input.path)
    }

    @Test
    fun rejectsUnexpectedImportKeys() {
        assertThrows(ConfigError.TypeMismatch::class.java) {
            proxyImportInput(
                ConfigValue.Obj(
                    mapOf(
                        "name" to ConfigValue.Str("config"),
                        "path" to ConfigValue.Str("~/workspace/.aharou/attachments/config.yaml"),
                        "extra" to ConfigValue.Str("value"),
                    ),
                ),
            )
        }
    }

    @Test
    fun hidesEndpointLikeLabels() {
        assertEquals("node-a", proxyLabel("node-a"))
        assertTrue(proxyLabel("example.com").startsWith("hidden:"))
    }

    @Test
    fun rejectsControlCharactersInNames() {
        assertThrows(ConfigError.InvalidValue::class.java) {
            proxyImportInput(
                ConfigValue.Obj(
                    mapOf(
                        "name" to ConfigValue.Str("config\n"),
                        "url" to ConfigValue.Str("https://example.invalid/config.yaml"),
                    ),
                ),
            )
        }
    }
}
