package com.aharou.feature.agent.presentation.component

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.presentation.ONBOARDING_DEMO_MODEL
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatModelSheetTest {
    private val provider = AIProviderConfig(
        id = "a", name = "A", type = ProviderType.OPENAI, apiKey = "", baseUrl = "", defaultModel = ""
    )

    @Test fun `仅引导强制打开且没有可选模型时展示预览`() {
        assertFalse(showOnboardingModelPreview(false, emptyList()))
        assertTrue(showOnboardingModelPreview(true, emptyList()))
        val disabled = provider.copy(isEnabled = false, models = listOf("real"))
        assertTrue(showOnboardingModelPreview(true, listOf(disabled, provider)))
        assertFalse(showOnboardingModelPreview(false, listOf(disabled, provider)))
    }

    @Test fun `真实模型即使与引导演示同名仍能正常选择`() {
        val active = provider.copy(models = listOf(ONBOARDING_DEMO_MODEL))
        assertFalse(showOnboardingModelPreview(true, listOf(provider, active)))
        assertFalse(showOnboardingModelPreview(false, listOf(active)))
    }
}
