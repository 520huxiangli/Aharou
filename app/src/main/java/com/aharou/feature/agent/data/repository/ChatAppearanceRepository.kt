package com.aharou.feature.agent.data.repository

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.chatAppearanceDataStore by preferencesDataStore(
    name = "chat_appearance_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 聊天气泡外观。
 *
 * 默认全部「跟随皮肤」：换皮肤时聊天区自动跟着变，不配置也不会出现两套观感。
 * 助手气泡默认关闭——对话区是扁平的文档流（助手正文直接铺在页面底色上），
 * 打开才给助手也套一层药丸。
 */
data class ChatAppearance(
    val userBubbleFollowsSkin: Boolean = true,
    val userBubbleColor: Long? = null,
    val userBubbleAlpha: Float = 1f,
    val assistantBubbleEnabled: Boolean = false,
    val assistantBubbleFollowsSkin: Boolean = true,
    val assistantBubbleColor: Long? = null,
    val assistantBubbleAlpha: Float = 1f,
    val bubbleCornerDp: Int = 14,
    /** 背景图文件名（存于私有目录）；null 表示纯色背景。 */
    val backgroundImagePath: String? = null,
    /** 背景模糊半径（dp）；0 不模糊。API 31 以下系统不支持，渲染层会忽略。 */
    val backgroundBlurDp: Int = 0,
    /** 背景压暗程度 0..1：背景图偏亮时靠它把正文衬出来。 */
    val backgroundDim: Float = 0f,
    val compactMessages: Boolean = false,
    val fontScalePercent: Int = DEFAULT_FONT_SCALE_PERCENT
) {
    companion object {
        const val DEFAULT_FONT_SCALE_PERCENT = 100
        val FONT_SCALE_RANGE = 70..200
    }
}

@Singleton
class ChatAppearanceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private companion object {
        val USER_FOLLOWS = booleanPreferencesKey("bubble_user_follows_skin")
        val USER_COLOR = longPreferencesKey("bubble_user_color")
        val USER_ALPHA = floatPreferencesKey("bubble_user_alpha")
        val ASSISTANT_ENABLED = booleanPreferencesKey("bubble_assistant_enabled")
        val ASSISTANT_FOLLOWS = booleanPreferencesKey("bubble_assistant_follows_skin")
        val ASSISTANT_COLOR = longPreferencesKey("bubble_assistant_color")
        val ASSISTANT_ALPHA = floatPreferencesKey("bubble_assistant_alpha")
        val COMPACT_MESSAGES = booleanPreferencesKey("compact_messages")
        val FONT_SCALE_PERCENT = intPreferencesKey("font_scale_percent")
        val CORNER = intPreferencesKey("bubble_corner_dp")
        val BACKGROUND_IMAGE = stringPreferencesKey("background_image")
        val BACKGROUND_BLUR = intPreferencesKey("background_blur_dp")
        val BACKGROUND_DIM = floatPreferencesKey("background_dim")

        /** 颜色不可能是 0 或负值，用它表示「没选过颜色，跟随皮肤」。 */
        const val NO_COLOR = -1L
    }

    val settingsFlow: Flow<ChatAppearance> = context.chatAppearanceDataStore.data.map { decode(it) }

    private fun decode(prefs: Preferences): ChatAppearance =
        ChatAppearance(
            userBubbleFollowsSkin = prefs[USER_FOLLOWS] ?: true,
            userBubbleColor = prefs[USER_COLOR]?.takeIf { it != NO_COLOR },
            userBubbleAlpha = prefs[USER_ALPHA] ?: 1f,
            assistantBubbleEnabled = prefs[ASSISTANT_ENABLED] ?: false,
            assistantBubbleFollowsSkin = prefs[ASSISTANT_FOLLOWS] ?: true,
            assistantBubbleColor = prefs[ASSISTANT_COLOR]?.takeIf { it != NO_COLOR },
            assistantBubbleAlpha = prefs[ASSISTANT_ALPHA] ?: 1f,
            bubbleCornerDp = prefs[CORNER] ?: 14,
            backgroundImagePath = prefs[BACKGROUND_IMAGE]?.takeIf { it.isNotBlank() },
            backgroundBlurDp = prefs[BACKGROUND_BLUR] ?: 0,
            backgroundDim = prefs[BACKGROUND_DIM] ?: 0f,
            compactMessages = prefs[COMPACT_MESSAGES] ?: false,
            fontScalePercent = prefs[FONT_SCALE_PERCENT]?.coerceIn(ChatAppearance.FONT_SCALE_RANGE)
                ?: ChatAppearance.DEFAULT_FONT_SCALE_PERCENT
        )

    /** 一次性写入整份设置：气泡项之间有联动，逐字段 setter 容易写出中间态。 */
    suspend fun update(transform: (ChatAppearance) -> ChatAppearance) {
        context.chatAppearanceDataStore.edit { prefs ->
            // 读和改必须在同一事务内，否则并发修改不同字段也会互相覆盖。
            val next = transform(decode(prefs))
            prefs[COMPACT_MESSAGES] = next.compactMessages
            prefs[FONT_SCALE_PERCENT] = next.fontScalePercent
            prefs[USER_FOLLOWS] = next.userBubbleFollowsSkin
            prefs[USER_COLOR] = next.userBubbleColor ?: NO_COLOR
            prefs[USER_ALPHA] = next.userBubbleAlpha
            prefs[ASSISTANT_ENABLED] = next.assistantBubbleEnabled
            prefs[ASSISTANT_FOLLOWS] = next.assistantBubbleFollowsSkin
            prefs[ASSISTANT_COLOR] = next.assistantBubbleColor ?: NO_COLOR
            prefs[ASSISTANT_ALPHA] = next.assistantBubbleAlpha
            prefs[CORNER] = next.bubbleCornerDp
            prefs[BACKGROUND_IMAGE] = next.backgroundImagePath.orEmpty()
            prefs[BACKGROUND_BLUR] = next.backgroundBlurDp
            prefs[BACKGROUND_DIM] = next.backgroundDim
        }
    }
}
