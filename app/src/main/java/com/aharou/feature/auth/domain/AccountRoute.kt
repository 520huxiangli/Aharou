package com.aharou.feature.auth.domain

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderCredentialType

/** 账号与签发方绑定，不能让表单里上次填的中转地址接收这次的授权。 */
internal data class AccountRoute(val baseUrl: String, val fullUrl: Boolean, val modelsUrl: String)

internal fun ProviderOAuthKind.accountRoute(): AccountRoute {
    val root = suggestedBaseUrl.trimEnd('/')
    return when (this) {
        ProviderOAuthKind.OPENAI_CODEX -> AccountRoute("$root/responses", true, "$root/models")
        ProviderOAuthKind.GITHUB_COPILOT -> AccountRoute("$root/chat/completions", true, "$root/models")
        ProviderOAuthKind.XAI, ProviderOAuthKind.OPENROUTER -> AccountRoute(root, false, "$root/models")
        ProviderOAuthKind.GEMINI, ProviderOAuthKind.ANTIGRAVITY -> AccountRoute(root, false, "$root/v1beta/models")
        else -> AccountRoute(root, false, "$root/v1/models")
    }
}

internal val AIProviderConfig.isOpenRouterLogin: Boolean
    get() = credentialType == ProviderCredentialType.API_KEY && oauthCredentialsCipher.isEmpty() &&
        oauthAccountLabel == "OpenRouter" && apiKey.isNotBlank() && !multiKeyEnabled

internal fun AIProviderConfig.accountHeaders(): Map<String, String> = customHeaders.filterKeys {
    it.lowercase() !in setOf("authorization", "proxy-authorization", "x-api-key", "x-goog-api-key", "cookie", "host", "chatgpt-account-id")
}
