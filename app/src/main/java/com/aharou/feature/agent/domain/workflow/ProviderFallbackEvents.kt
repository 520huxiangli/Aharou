package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.isQuotaExhausted
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig

/**
 * 跨供应商回退的两个事件构造器：只描述「切了谁 / 为什么 / 备用为何没接上」，不改变回退触发条件。
 * 放在单独文件是因为 StatefulAgentWorkflow 有单文件行数棘轮。
 */
internal const val FALLBACK_REASON_QUOTA = "quota_exhausted"
internal const val FALLBACK_REASON_KEY = "key_unusable"

/** 回退原因里附带的原始错误摘要上限。 */
private const val MAX_FALLBACK_REASON_CHARS = 200

/** 回退真的发生：主供应商 → 备用。 */
internal fun switchedFallbackEvent(
    origin: AIProviderConfig,
    target: AIProviderConfig,
    e: Exception
): AgentEvent.ProviderFallback {
    val (code, reason) = fallbackReason(e)
    return AgentEvent.ProviderFallback(
        fromName = origin.name,
        toName = target.name,
        reason = reason,
        reasonCode = code,
        fromProviderId = origin.id,
        toProviderId = target.id,
        toModel = target.effectiveModel,
        outcome = AgentEvent.ProviderFallback.Outcome.SWITCHED
    )
}

/** 备用也没接上、准备撤销覆盖：说清楚备用为何不行，以及回退到谁。 */
internal suspend fun revertedFallbackEvent(
    sessionId: String?,
    backup: AIProvider,
    e: Exception,
    aiProviderRepository: AIProviderRepository,
    sessionUseCase: SessionUseCase,
    defaultModelSettingsRepository: DefaultModelSettingsRepository
): AgentEvent.ProviderFallback {
    val (code, reason) = fallbackReason(e)
    val backupName = aiProviderRepository.getProviderById(backup.providerId)?.name ?: backup.providerId
    val primary = resolvePrimaryProvider(sessionId, aiProviderRepository, sessionUseCase, defaultModelSettingsRepository)
    return AgentEvent.ProviderFallback(
        fromName = backupName,
        toName = primary?.name.orEmpty(),
        reason = reason,
        reasonCode = code,
        fromProviderId = backup.providerId,
        toProviderId = primary?.id.orEmpty(),
        toModel = primary?.effectiveModel.orEmpty(),
        outcome = AgentEvent.ProviderFallback.Outcome.REVERTED,
        failure = (e.message ?: e.javaClass.simpleName).take(MAX_FALLBACK_REASON_CHARS)
    )
}

/**
 * 不看回退覆盖，解析会话本身应走的供应商：回退撤销时用来解释「切回了谁」。
 * 与会话绑定 / 默认供应商的判断口径一致，只是少了覆盖优先那一步。
 */
private suspend fun resolvePrimaryProvider(
    sessionId: String?,
    aiProviderRepository: AIProviderRepository,
    sessionUseCase: SessionUseCase,
    defaultModelSettingsRepository: DefaultModelSettingsRepository
): AIProviderConfig? {
    if (sessionId != null) {
        val boundProviderId = sessionUseCase.getSessionById(sessionId)?.providerId
        if (!boundProviderId.isNullOrBlank()) {
            val config = aiProviderRepository.getProviderById(boundProviderId)
            if (config != null && config.isEnabled && config.hasUsableApiKey) return config
        }
    }
    val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId()
    if (defaultProviderId.isBlank()) return null
    return aiProviderRepository.getProviderById(defaultProviderId)?.takeIf { it.isEnabled && it.hasUsableApiKey }
}

private fun fallbackReason(e: Exception): Pair<String, String> {
    val code = if (e.isQuotaExhausted()) FALLBACK_REASON_QUOTA else FALLBACK_REASON_KEY
    val label = if (code == FALLBACK_REASON_QUOTA) "额度已用尽" else "Key 不可用或鉴权失败"
    val detail = (e.message ?: e.javaClass.simpleName).take(MAX_FALLBACK_REASON_CHARS)
    return code to "$label：$detail"
}
