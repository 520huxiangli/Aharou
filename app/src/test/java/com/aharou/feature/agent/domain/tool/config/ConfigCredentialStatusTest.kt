package com.aharou.feature.agent.domain.tool.config

import com.aharou.core.config.CONFIG_MASK_TEXT
import com.aharou.core.config.ConfigValue
import com.aharou.feature.settings.data.credentialStatus
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.model.ProviderKey
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConfigCredentialStatusTest {
    private val provider = AIProviderConfig("a", "example", ProviderType.OPENAI, "", baseUrl = "", defaultModel = "demo")

    @Test fun maskedReadsDistinguishPresenceWithoutShowingContent() {
        for (name in listOf("api_key", "api_keys", "proxy_password")) {
            val empty = buildJsonObject { putConfigReadValue("providers.a.$name", ConfigValue.Str(" "), true) }
            val filled = buildJsonObject { putConfigReadValue("providers.a.$name", ConfigValue.Str("fixture-value"), true) }
            assertEquals(JsonPrimitive(false), empty["configured"])
            assertEquals(JsonPrimitive(true), filled["configured"])
            assertEquals(empty["value"], filled["value"])
            assertEquals(JsonPrimitive(ConfigValue.Str(CONFIG_MASK_TEXT).jsonString()), filled["value"])
            assertFalse(filled.toString().contains("fixture-value"))
        }
    }

    @Test fun writeOnlyAndUnrelatedFieldsDoNotClaimConfiguration() {
        for (path in listOf("providers.a.api_keys_paste", "other.a.api_key")) {
            val result = buildJsonObject { putConfigReadValue(path, ConfigValue.Str("count"), true) }
            assertFalse("configured" in result)
            assertFalse(result.toString().contains("count"))
        }
    }

    @Test fun emptyAndSingleFallbackHaveDifferentStatus() {
        val empty = provider.credentialStatus().value
        assertEquals(ConfigValue.Str("no_api_key"), empty["mode"])
        assertEquals(ConfigValue.Bool(false), empty["credential_configured"])
        val fallback = provider.copy(apiKey = "fixture-value", multiKeyEnabled = true, apiKeys = listOf(ProviderKey(" ")))
            .credentialStatus().value
        assertEquals(ConfigValue.Str("single_key"), fallback["mode"])
        assertEquals(ConfigValue.Int(1), fallback["positive_weight_candidates"])
        assertFalse(fallback.toString().contains("fixture-value"))
    }

    @Test fun countExcludesBlankAndDisabledEntriesWithoutExposingTheirValues() {
        val config = provider.copy(multiKeyEnabled = true, apiKey = "fixture-fallback", apiKeys = listOf(
            ProviderKey("fixture-off", 0, "fixture-address"), ProviderKey("fixture-on", 2), ProviderKey("")
        ))
        val data = config.credentialStatus()
        assertEquals(ConfigValue.Str("multi_key"), data.value["mode"])
        assertEquals(ConfigValue.Int(2), data.value["multi_key_count"])
        assertEquals(ConfigValue.Int(1), data.value["positive_weight_candidates"])
        assertFalse(data.jsonString().contains("fixture"))
        val disabled = config.copy(apiKeys = listOf(ProviderKey("fixture-off", 0))).credentialStatus()
        assertEquals(ConfigValue.Int(0), disabled.value["positive_weight_candidates"])
    }

    @Test fun oauthIsNotInferredFromAStoredApiKey() {
        val account = provider.copy(apiKey = "fixture-key", credentialType = ProviderCredentialType.OAUTH)
        assertEquals(ConfigValue.Bool(false), account.credentialStatus().value["credential_configured"])
        val data = account.copy(oauthCredentialsCipher = "fixture-cipher").credentialStatus()
        assertEquals(ConfigValue.Str("oauth"), data.value["mode"])
        assertEquals(ConfigValue.Bool(true), data.value["credential_configured"])
        assertEquals(ConfigValue.Int(0), data.value["positive_weight_candidates"])
        assertFalse(data.jsonString().contains("fixture"))
    }
}
