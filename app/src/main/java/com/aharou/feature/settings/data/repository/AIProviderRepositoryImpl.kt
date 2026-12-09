package com.aharou.feature.settings.data.repository

import com.aharou.core.security.KeystoreCipher
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.settings.data.local.dao.AIProviderDao
import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.KeyRotationStrategy
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import com.aharou.feature.settings.domain.model.ProviderType
import com.aharou.feature.settings.domain.model.ProxyType
import com.aharou.feature.settings.domain.model.parseProviderKeyLines
import com.aharou.feature.settings.domain.model.sanitized
import com.aharou.feature.settings.domain.model.toProviderKeyLines
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AIProviderRepositoryImpl @Inject constructor(
    private val aiProviderDao: AIProviderDao,
    private val agentDatabase: AgentDatabase
) : AIProviderRepository {

    /**
     * 本进程内解不开的密文字段：providerId → 字段名。
     *
     * Keystore 主密钥失效、换机直拷数据、密文被截断时，密文会解成空值；此时任何一次全量保存
     * （改个开关、切个模型、agent 走配置通道改字段）都会把空值加密写回，用户的 API Key 就真的没了。
     * 记下这些字段，保存时沿用数据库里的旧密文，等用户自己重新填写。
     */
    private val undecryptableFields =
        java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    /** 解密失败时登记字段并返回空串；用户本来就没填的空串不登记。 */
    private fun decryptedOrNull(raw: String, providerId: String, field: String): String {
        if (raw.isEmpty()) return ""
        KeystoreCipher.decryptStringOrNull(raw)?.let { return it }
        undecryptableFields.getOrPut(providerId) { java.util.Collections.synchronizedSet(mutableSetOf()) }
            .add(field)
        FileLogger.w(TAG, "密文解不开，保存时将保留原值 provider=$providerId field=$field")
        return ""
    }
    private companion object {
        const val TAG = "AIProviderRepo"
        private val json = Json { ignoreUnknownKeys = true }

        /** 受 Keystore 加密保护的字段名，解密失败登记与保存兜底共用同一套标识。 */
        private const val FIELD_API_KEY = "apiKey"
        private const val FIELD_API_KEYS = "apiKeys"
        private const val FIELD_PROXY_PASSWORD = "proxyPassword"
        private const val FIELD_CUSTOM_HEADERS = "customHeaders"
        private const val FIELD_SCRIPT_PARAMS = "scriptParams"

        private fun encodeMap(map: Map<String, String>): String =
            if (map.isEmpty()) "" else json.encodeToString(map)

        private fun decodeMap(raw: String): Map<String, String> =
            if (raw.isBlank()) emptyMap()
            else runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())

    }

    override fun getAllProviders(): Flow<List<AIProviderConfig>> {
        return aiProviderDao.getAllProviders().map { entities ->
            entities.map { it.toDomainModel() }
        }.flowOn(Dispatchers.IO)
    }

    override suspend fun getProviderById(id: String): AIProviderConfig? = withContext(Dispatchers.IO) {
        aiProviderDao.getProviderById(id)?.toDomainModel()
    }

    /**
     * 保存提供商。排序值以数据库当前值为准（重排可能异步持久化，UI 传入的
     * sortOrder 可能陈旧，直接使用会撤销刚完成的排序）；新提供商取最大排序 +1。
     */
    override suspend fun saveProvider(provider: AIProviderConfig): Unit = withContext(Dispatchers.IO) {
        agentDatabase.withTransaction {
            val current = aiProviderDao.getProviderById(provider.id)
            // 设置页/配置通道保存的是 API Key 形态的配置；旧行是 OAuth 登录时不能把凭据顺手洗掉，
            // 除非调用方显式传了新的 OAuth 值（退出登录/重新登录走 updateOAuthCredential）。
            val merged = if (
                provider.credentialType == ProviderCredentialType.API_KEY &&
                provider.oauthCredentialsCipher.isEmpty() &&
                current?.credentialType == AIProviderEntity.CREDENTIAL_OAUTH
            ) {
                provider.copy(
                    credentialType = ProviderCredentialType.OAUTH,
                    oauthCredentialsCipher = current.oauthCredentialsCipher,
                    oauthAccountLabel = current.oauthAccountLabel
                )
            } else {
                provider
            }
            val sortOrder = current?.sortOrder ?: (aiProviderDao.getMaxSortOrder() + 1)
            FileLogger.i(TAG, "保存提供商 id=${provider.id} name=${provider.name} sortOrder=$sortOrder")
            aiProviderDao.insertProvider(
                merged.copy(sortOrder = sortOrder).sanitized()
                    .toEntity(preservedCiphertextOf(provider, current))
            )
        }
    }

    /**
     * 本次保存应原样写回的密文字段。
     *
     * 只对「读的时候解不开、写的时候仍然是空」的字段生效：用户改个不相关的开关不该顺便把
     * 失效的 API Key 洗成空串。用户真想清空时，先删后建（新行没有旧密文）仍然能清掉。
     */
    private fun preservedCiphertextOf(
        provider: AIProviderConfig,
        current: AIProviderEntity?
    ): Map<String, String> {
        val fields = undecryptableFields[provider.id] ?: return emptyMap()
        if (current == null) {
            undecryptableFields.remove(provider.id)
            return emptyMap()
        }
        val plain = mapOf(
            FIELD_API_KEY to provider.apiKey,
            FIELD_API_KEYS to provider.apiKeys.toProviderKeyLines(),
            FIELD_PROXY_PASSWORD to provider.proxyPassword,
            FIELD_CUSTOM_HEADERS to if (provider.customHeaders.isEmpty()) "" else "x",
            FIELD_SCRIPT_PARAMS to if (provider.scriptParams.isEmpty()) "" else "x",
        )
        val old = mapOf(
            FIELD_API_KEY to current.apiKey,
            FIELD_API_KEYS to current.apiKeys,
            FIELD_PROXY_PASSWORD to current.proxyPassword,
            FIELD_CUSTOM_HEADERS to current.customHeaders,
            FIELD_SCRIPT_PARAMS to current.scriptParams,
        )
        val kept = fields.filter { (plain[it] ?: "").isEmpty() && (old[it] ?: "").isNotEmpty() }
            .associateWith { old.getValue(it) }
        // 保留过一次就清掉登记：同一份失效密文不必每次都再走一遍合并；真正重新填好后自然恢复常态。
        if (kept.isNotEmpty()) undecryptableFields.remove(provider.id)
        return kept
    }

    /**
     * 按传入顺序重排提供商。只写 id + sortOrder 两列，
     * 避免整行 REPLACE 覆盖并发修改的其它字段（如 apiKey/模型列表）。
     */
    override suspend fun reorderProviders(providers: List<AIProviderConfig>) {
        FileLogger.d(TAG, "重排提供商 共 ${providers.size} 个")
        agentDatabase.withTransaction {
            providers.forEachIndexed { index, p -> aiProviderDao.updateSortOrder(p.id, index) }
        }
    }

    override suspend fun deleteProvider(id: String) {
        FileLogger.i(TAG, "删除提供商 id=$id")
        aiProviderDao.deleteProvider(id)
    }

    override suspend fun setSelectedModel(id: String, model: String) {
        FileLogger.i(TAG, "切换模型 provider=$id model=$model")
        aiProviderDao.setSelectedModel(id, model)
    }

    override suspend fun updateModels(id: String, models: List<String>) {
        FileLogger.d(TAG, "更新模型列表 provider=$id 共 ${models.size} 个")
        aiProviderDao.setModels(id, models.joinToString("\n"))
    }

    override suspend fun setProviderEnabled(id: String, isEnabled: Boolean) {
        FileLogger.i(TAG, "设置提供商状态 provider=$id isEnabled=$isEnabled")
        aiProviderDao.setProviderEnabled(id, isEnabled)
    }

    override suspend fun deleteProviders(ids: List<String>) {
        if (ids.isEmpty()) return
        FileLogger.i(TAG, "批量删除提供商 共 ${ids.size} 个")
        aiProviderDao.deleteProviders(ids)
    }

    override suspend fun setProvidersEnabled(ids: List<String>, isEnabled: Boolean) {
        if (ids.isEmpty()) return
        FileLogger.i(TAG, "批量设置提供商状态 共 ${ids.size} 个 isEnabled=$isEnabled")
        aiProviderDao.setProvidersEnabled(ids, isEnabled)
    }

    private fun AIProviderEntity.toDomainModel(): AIProviderConfig {
        val modelList = models.split("\n").map { it.substringBefore('|').trim() }.filter { it.isNotEmpty() }
        return AIProviderConfig(
            id = id,
            name = name,
            type = try { ProviderType.valueOf(type) } catch (e: Exception) { ProviderType.OPENAI },
            apiKey = decryptedOrNull(apiKey, id, FIELD_API_KEY),
            multiKeyEnabled = multiKeyEnabled,
            apiKeys = parseProviderKeyLines(decryptedOrNull(apiKeys, id, FIELD_API_KEYS)),
            keyRotationStrategy = runCatching { KeyRotationStrategy.valueOf(keyRotationStrategy) }
                .getOrDefault(KeyRotationStrategy.SEQUENTIAL),
            keyFailoverThreshold = keyFailoverThreshold,
            keyCooldownMinutes = keyCooldownMinutes,
            keySwitchStatusCodes = keySwitchStatusCodes
                .split(",").mapNotNull { it.trim().toIntOrNull() }.distinct(),
            maxConcurrentRequests = maxConcurrentRequests,
            baseUrl = baseUrl,
            defaultModel = defaultModel,
            models = modelList,
            selectedModel = selectedModel.ifBlank { defaultModel },
            isEnabled = isEnabled,
            useFullUrl = useFullUrl,
            useResponseApi = useResponseApi,
            useResponseWebSocket = useResponseWebSocket,
            anthropicCacheBreakpoints = anthropicCacheBreakpoints,
            openaiChatCacheKey = openaiChatCacheKey,
            dashboardScriptPath = dashboardScriptPath,
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            proxyEnabled = proxyEnabled,
            proxyType = runCatching { ProxyType.valueOf(proxyType) }.getOrDefault(ProxyType.HTTP),
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUsername,
            proxyPassword = decryptedOrNull(proxyPassword, id, FIELD_PROXY_PASSWORD),
            customHeaders = decodeMap(decryptedOrNull(customHeaders, id, FIELD_CUSTOM_HEADERS)),
            scriptParams = decodeMap(decryptedOrNull(scriptParams, id, FIELD_SCRIPT_PARAMS)),
            customIcon = customIcon,
            fallbackProviderId = fallbackProviderId,
            fallbackModel = fallbackModel,
            requestMiddleware = requestMiddleware,
            credentialType = runCatching { ProviderCredentialType.valueOf(credentialType) }
                .getOrDefault(ProviderCredentialType.API_KEY),
            oauthCredentialsCipher = oauthCredentialsCipher,
            oauthAccountLabel = oauthAccountLabel
        ).sanitized()
    }

    private fun AIProviderConfig.toEntity(cipherOverride: Map<String, String> = emptyMap()): AIProviderEntity {
        return AIProviderEntity(
            id = id,
            name = name,
            type = type.name,
            apiKey = cipherOverride[FIELD_API_KEY] ?: KeystoreCipher.encryptString(apiKey),
            multiKeyEnabled = multiKeyEnabled,
            apiKeys = cipherOverride[FIELD_API_KEYS] ?: KeystoreCipher.encryptString(apiKeys.toProviderKeyLines()),
            keyRotationStrategy = keyRotationStrategy.name,
            keyFailoverThreshold = keyFailoverThreshold,
            keyCooldownMinutes = keyCooldownMinutes,
            keySwitchStatusCodes = keySwitchStatusCodes.joinToString(","),
            maxConcurrentRequests = maxConcurrentRequests,
            baseUrl = baseUrl,
            useFullUrl = useFullUrl,
            defaultModel = defaultModel,
            models = models.joinToString("\n"),
            selectedModel = selectedModel,
            isEnabled = isEnabled,
            useResponseApi = useResponseApi,
            useResponseWebSocket = useResponseWebSocket,
            anthropicCacheBreakpoints = anthropicCacheBreakpoints,
            openaiChatCacheKey = openaiChatCacheKey,
            dashboardScriptPath = dashboardScriptPath,
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            proxyEnabled = proxyEnabled,
            proxyType = proxyType.name,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUsername,
            proxyPassword = cipherOverride[FIELD_PROXY_PASSWORD] ?: KeystoreCipher.encryptString(proxyPassword),
            customHeaders = cipherOverride[FIELD_CUSTOM_HEADERS] ?: KeystoreCipher.encryptString(encodeMap(customHeaders)),
            scriptParams = cipherOverride[FIELD_SCRIPT_PARAMS] ?: KeystoreCipher.encryptString(encodeMap(scriptParams)),
            customIcon = customIcon,
            fallbackProviderId = fallbackProviderId,
            fallbackModel = fallbackModel,
            requestMiddleware = requestMiddleware,
            credentialType = credentialType.name,
            oauthCredentialsCipher = oauthCredentialsCipher,
            oauthAccountLabel = oauthAccountLabel
        )
    }

    override suspend fun updateOAuthCredential(
        id: String,
        credentialType: ProviderCredentialType,
        credentialsCipher: String,
        accountLabel: String
    ) = withContext(Dispatchers.IO) {
        aiProviderDao.updateOAuthCredential(
            id = id,
            credentialType = credentialType.name,
            cipher = credentialsCipher,
            accountLabel = accountLabel
        )
        FileLogger.i(
            TAG,
            "更新 OAuth 凭据 provider=$id type=${credentialType.name} hasCredential=${credentialsCipher.isNotEmpty()}"
        )
    }
}
