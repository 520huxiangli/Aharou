package com.aharou.feature.voice.correction

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.voiceCorrectionDataStore by preferencesDataStore(
    name = "voice_correction",
    corruptionHandler = preferencesCorruptionHandler,
)

/**
 * 语音纠错的开关。
 *
 * 三项都默认关：校对要发一次模型请求，让用户自己决定值不值。关掉后 [VoiceCorrectionEngine]
 * 在第一步就返回原文，不会调模型、不会写历史。
 *
 * 设置页接线的位置：`enabled` / `autoApply` / `learning` 三组读写都已就绪，
 * UI 只要调 [setEnabled]、[setAutoApply]、[setLearning] 即可，不需要再碰存储。
 */
@Singleton
class VoiceCorrectionSettings @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    /** 总开关：是否允许对识别结果跑一次模型纠错。 */
    val enabled: Flow<Boolean> = context.voiceCorrectionDataStore.data
        .map { it[KEY_ENABLED] ?: false }

    /** 纠错结果是否自动替换输入框内容；关着就只记历史与建议，不动用户的字。 */
    val autoApply: Flow<Boolean> = context.voiceCorrectionDataStore.data
        .map { it[KEY_AUTO_APPLY] ?: false }

    /** 是否从「用户改过的文本」里学听错对（纯本地，不联网）。 */
    val learning: Flow<Boolean> = context.voiceCorrectionDataStore.data
        .map { it[KEY_LEARNING] ?: false }

    suspend fun isEnabled(): Boolean = context.voiceCorrectionDataStore.data.first()[KEY_ENABLED] ?: false

    suspend fun isAutoApply(): Boolean = context.voiceCorrectionDataStore.data.first()[KEY_AUTO_APPLY] ?: false

    suspend fun isLearning(): Boolean = context.voiceCorrectionDataStore.data.first()[KEY_LEARNING] ?: false

    suspend fun setEnabled(value: Boolean) {
        context.voiceCorrectionDataStore.edit { it[KEY_ENABLED] = value }
    }

    suspend fun setAutoApply(value: Boolean) {
        context.voiceCorrectionDataStore.edit { it[KEY_AUTO_APPLY] = value }
    }

    suspend fun setLearning(value: Boolean) {
        context.voiceCorrectionDataStore.edit { it[KEY_LEARNING] = value }
    }

    private companion object {
        val KEY_ENABLED = booleanPreferencesKey("correction_enabled")
        val KEY_AUTO_APPLY = booleanPreferencesKey("correction_auto_apply")
        val KEY_LEARNING = booleanPreferencesKey("correction_learning")
    }
}
