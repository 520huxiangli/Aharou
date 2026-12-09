package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 造一个用完即弃的 provider：不做工具循环、不带会话状态的一次性调用（规则整理、建议生成这类）。
 *
 * 与主链路（StatefulAgentWorkflow）的区别只有「不共享实例」：多 Key 轮换、并发闸门、缓存开关、
 * 超时与重试统一委托 [ProviderInstanceFactory]，避免同一次任务里两条路的装配口径漂移。
 */
@Singleton
class OneShotProviderFactory @Inject constructor(
    private val sessionUseCase: SessionUseCase,
    private val aiProviderRepository: AIProviderRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val providerInstanceFactory: ProviderInstanceFactory,
) {

    /** 按会话绑定的供应商造实例；[sessionId] 为空、绑定不可用或 Key 全在冷却中时返回 null。 */
    suspend fun create(sessionId: String?): AIProvider? {
        val config = resolveConfig(sessionId) ?: return null
        if (config.effectiveModel.isBlank()) return null
        return runCatching {
            // 一次性调用走 complete()，关闭 WebSocket 免得为单次请求开长连接。
            providerInstanceFactory.create(
                config.copy(useResponseWebSocket = false),
                sessionId?.takeIf { it.isNotBlank() }
            )
        }.getOrNull()
    }

    private suspend fun resolveConfig(sessionId: String?): AIProviderConfig? {
        if (sessionId != null) {
            val session = runCatching { sessionUseCase.getSessionById(sessionId) }.getOrNull()
            val boundProvider = session?.providerId
            if (!boundProvider.isNullOrBlank()) {
                val config = aiProviderRepository.getProviderById(boundProvider)
                if (config != null && config.isEnabled && config.hasUsableApiKey) {
                    val boundModel = session?.model
                    if (!boundModel.isNullOrBlank() && boundModel in config.models) {
                        return config.copy(selectedModel = boundModel)
                    }
                    if (boundModel.isNullOrBlank()) return config
                }
            }
        }
        val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId()
        val defaultModel = defaultModelSettingsRepository.getDefaultModel()
        if (defaultProviderId.isNotBlank() && defaultModel.isNotBlank()) {
            val config = aiProviderRepository.getProviderById(defaultProviderId)
            if (config != null && config.isEnabled && config.hasUsableApiKey && defaultModel in config.models) {
                return config.copy(selectedModel = defaultModel)
            }
        }
        return null
    }
}
