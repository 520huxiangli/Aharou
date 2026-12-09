package com.aharou.feature.settings.domain.repository

import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderCredentialType
import kotlinx.coroutines.flow.Flow

interface AIProviderRepository {
    fun getAllProviders(): Flow<List<AIProviderConfig>>
    suspend fun getProviderById(id: String): AIProviderConfig?
    suspend fun saveProvider(provider: AIProviderConfig)
    suspend fun deleteProvider(id: String)
    suspend fun setSelectedModel(id: String, model: String)
    suspend fun updateModels(id: String, models: List<String>)
    suspend fun setProviderEnabled(id: String, isEnabled: Boolean)

    /** 批量删除提供商，单次写入。 */
    suspend fun deleteProviders(ids: List<String>)

    /** 批量启停提供商，单次写入。 */
    suspend fun setProvidersEnabled(ids: List<String>, isEnabled: Boolean)

    /** 按传入顺序重排提供商（重分配 sortOrder 并整体保存）。 */
    suspend fun reorderProviders(providers: List<AIProviderConfig>)

    /** 只写 OAuth 三列（凭据类型、加密凭据、账号标签），不动其它字段。 */
    suspend fun updateOAuthCredential(
        id: String,
        credentialType: ProviderCredentialType,
        credentialsCipher: String,
        accountLabel: String
    )
}
