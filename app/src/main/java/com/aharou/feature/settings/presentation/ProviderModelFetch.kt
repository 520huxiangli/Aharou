package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.domain.model.AIProviderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val ONBOARDING_DEMO_MODEL = "deepseek-v4-flash"

internal class ProviderModelFetch(private val providerId: String, val isDemo: Boolean) {
    private val result = MutableStateFlow<FetchState>(
        if (isDemo) FetchState.Success(listOf(ONBOARDING_DEMO_MODEL)) else FetchState.Idle
    )
    val state = result.asStateFlow()
    private var request: Job? = null
    private var closed = false

    fun start(scope: CoroutineScope, provider: AIProviderConfig, fetch: suspend (AIProviderConfig) -> FetchState) {
        if (closed || isDemo || provider.id != providerId) return
        request?.cancel()
        result.value = FetchState.Loading
        request = scope.launch {
            val response = fetch(provider)
            if (isActive) result.value = response
        }
    }

    fun staleModels(currentProviderId: String, models: List<String>): List<String> {
        if (closed || isDemo || currentProviderId != providerId) return emptyList()
        val response = result.value as? FetchState.Success ?: return emptyList()
        val remote = response.models.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return if (remote.isEmpty()) emptyList() else models.filterNot { it in remote }
    }

    fun close() {
        closed = true
        request?.cancel()
        result.value = FetchState.Idle
    }
}
