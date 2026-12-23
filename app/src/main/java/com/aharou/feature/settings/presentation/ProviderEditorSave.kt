package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.domain.model.AIProviderConfig

// 自动保存和返回共用一个队列，避免旧写入晚于新写入完成，或旧回调关闭新草稿。
internal class ProviderSaveQueue(private var committed: AIProviderConfig?) {
    private var busy = false
    private var pending: (() -> Unit)? = null

    fun submit(
        draft: AIProviderConfig, existing: Boolean,
        save: (AIProviderConfig, (Boolean) -> Unit) -> Unit,
        done: (Boolean) -> Unit
    ) {
        if (busy) {
            pending = { submit(draft, existing, save, done) }
            return
        }
        val emptyNew = !existing && committed == null && draft.apiKey.isBlank() &&
            draft.apiKeys.none { it.value.isNotBlank() } && draft.models.none { it.isNotBlank() } &&
            draft.oauthCredentialsCipher.isBlank()
        if (emptyNew || draft == committed) return done(true)
        busy = true
        save(draft) { success ->
            if (success) committed = draft
            busy = false
            val next = pending
            pending = null
            if (next != null) next() else done(success)
        }
    }
}

internal fun AIProviderConfig.withAvailableModels(models: List<String>): AIProviderConfig {
    val available = models.toSet()
    val fallback = models.firstOrNull().orEmpty()
    return copy(
        models = models,
        defaultModel = defaultModel.takeIf { it in available } ?: fallback,
        selectedModel = selectedModel.takeIf { it in available } ?: fallback
    )
}
