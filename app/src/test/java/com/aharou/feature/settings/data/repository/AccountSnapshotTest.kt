package com.aharou.feature.settings.data.repository

import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountSnapshotTest {
    private val row = AIProviderEntity(id = "p", name = "test", type = "OPENAI", apiKey = "",
        baseUrl = "https://example.invalid", defaultModel = "m")
    private val router = row.copy(apiKey = "encrypted-fixture", oauthAccountLabel = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1")

    @Test fun loginCannotReplaceCredentialsAddedWhileBrowserWasOpen() {
        assertEquals(true, row.canStoreOpenRouterLogin())
        for (occupied in listOf(row.copy(apiKey = "occupied"), row.copy(apiKeys = "occupied"),
            row.copy(oauthCredentialsCipher = "occupied"), row.copy(type = "GEMINI"))) {
            assertEquals(false, occupied.canStoreOpenRouterLogin())
        }
    }

    @Test fun legacyAndCurrentTypesAreReadIdentically() {
        for (value in listOf("oauth", "OAUTH")) assertEquals(ProviderCredentialType.OAUTH, storedCredentialType(value))
        for (value in listOf("api_key", "API_KEY")) assertEquals(ProviderCredentialType.API_KEY, storedCredentialType(value))
    }

    @Test fun renameCannotUndoRefreshOrSignOut() {
        val saved = row.copy(credentialType = "OAUTH", oauthCredentialsCipher = "new")
        val stale = saved.copy(name = "renamed", oauthCredentialsCipher = "old")
        assertEquals(saved.copy(name = "renamed"), stale.mergeAccountSnapshot(saved, false))
        assertEquals(row.copy(name = "renamed"), stale.mergeAccountSnapshot(row, false))
    }

    @Test fun delayedSaveAcrossOpenRouterLoginAndLogoutPreservesTheCurrentKey() {
        assertEquals(router, row.mergeAccountSnapshot(router, true))
        assertEquals(row, router.mergeAccountSnapshot(row, false))
    }

    @Test fun manuallyReplacedKeyIsNotAnOpenRouterLogin() {
        val manual = router.copy(apiKey = "replacement")
        val merged = manual.mergeAccountSnapshot(router, true)
        assertEquals("", merged.oauthAccountLabel)
        assertEquals(manual.apiKey, merged.apiKey)
        assertEquals(merged, router.mergeAccountSnapshot(merged, false))
    }
}
