package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderEditorSaveTest {
    @Test
    fun removedSelectedAndDefaultModelsFallBackToFirstAvailable() {
        val provider = AIProviderConfig(
            id = "provider",
            name = "Provider",
            type = ProviderType.OPENAI,
            apiKey = "",
            baseUrl = "https://example.com",
            defaultModel = "removed-default",
            models = listOf("removed-default", "removed-selected", "available"),
            selectedModel = "removed-selected"
        )

        val saved = provider.withAvailableModels(listOf("available", "other"))

        assertEquals(listOf("available", "other"), saved.models)
        assertEquals("available", saved.defaultModel)
        assertEquals("available", saved.selectedModel)
    }

    @Test
    fun emptyModelListClearsRemovedSelections() {
        val provider = AIProviderConfig(
            id = "provider",
            name = "Provider",
            type = ProviderType.OPENAI,
            apiKey = "",
            baseUrl = "https://example.com",
            defaultModel = "removed",
            models = listOf("removed"),
            selectedModel = "removed"
        )

        val saved = provider.withAvailableModels(emptyList())

        assertEquals("", saved.defaultModel)
        assertEquals("", saved.selectedModel)
    }
}
