package com.aharou.feature.settings.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AIProviderDao {
    @Query("SELECT * FROM ai_providers ORDER BY sortOrder ASC, id ASC")
    fun getAllProviders(): Flow<List<AIProviderEntity>>

    @Query("SELECT * FROM ai_providers ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllProvidersOnce(): List<AIProviderEntity>

    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM ai_providers")
    suspend fun getMaxSortOrder(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllProviders(providers: List<AIProviderEntity>)

    /** 仅更新排序值，避免整行 REPLACE 覆盖并发修改的其它字段。 */
    @Query("UPDATE ai_providers SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: String, sortOrder: Int)

    @Query("SELECT * FROM ai_providers WHERE id = :id")
    suspend fun getProviderById(id: String): AIProviderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProvider(provider: AIProviderEntity)

    @Query("DELETE FROM ai_providers WHERE id = :id")
    suspend fun deleteProvider(id: String)

    @Query("UPDATE ai_providers SET selectedModel = :model WHERE id = :id")
    suspend fun setSelectedModel(id: String, model: String)

    @Query("UPDATE ai_providers SET models = :models WHERE id = :id")
    suspend fun setModels(id: String, models: String)

    @Query("UPDATE ai_providers SET isEnabled = :isEnabled WHERE id = :id")
    suspend fun setProviderEnabled(id: String, isEnabled: Boolean)

    /** 批量删除：单条 SQL 完成，避免逐条删除触发多次表变更通知。 */
    @Query("DELETE FROM ai_providers WHERE id IN (:ids)")
    suspend fun deleteProviders(ids: List<String>)

    @Query("UPDATE ai_providers SET isEnabled = :isEnabled WHERE id IN (:ids)")
    suspend fun setProvidersEnabled(ids: List<String>, isEnabled: Boolean)

    /** 只写 OAuth 三列，避免整行 REPLACE 覆盖并发修改的其它字段。 */
    @Query(
        "UPDATE ai_providers SET credential_type = :credentialType, " +
            "oauth_credentials_cipher = :cipher, oauth_account_label = :accountLabel WHERE id = :id"
    )
    suspend fun updateOAuthCredential(id: String, credentialType: String, cipher: String, accountLabel: String)
}
