package com.aharou.feature.agent.presentation.component

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private val Context.sessionReadDataStore by preferencesDataStore(name = "session_read_state")

/**
 * 「这个会话我上次读到什么时候」。
 *
 * 未读 = 会话的 updatedAt 晚于已读时间，且当前不在看它。用 DataStore 存每个会话的已读时间戳，
 * 不往会话表加字段：未读是本地阅读状态，换设备/恢复备份时重新算一遍就行，
 * 不该跟着会话数据一起同步，也不值得为它动数据库迁移。
 *
 * 对外是只读 StateFlow + 一个 markRead，Composable 直接观察即可。
 */
internal object SessionReadState {

    private const val KEY_PREFIX = "read_at_"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _readAt = MutableStateFlow<Map<String, Long>>(emptyMap())
    val readAt: StateFlow<Map<String, Long>> = _readAt.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    /** 首次调用时绑定 Context 并开始收集；重复调用无副作用。 */
    fun init(context: Context) {
        if (appContext != null) return
        synchronized(this) {
            if (appContext != null) return
            val app = context.applicationContext
            appContext = app
            scope.launch {
                app.sessionReadDataStore.data.collect { prefs ->
                    _readAt.value = prefs.asMap().mapNotNull { (key, value) ->
                        val name = key.name
                        val at = value as? Long ?: return@mapNotNull null
                        if (!name.startsWith(KEY_PREFIX)) return@mapNotNull null
                        name.removePrefix(KEY_PREFIX).takeIf { it.isNotEmpty() }?.let { it to at }
                    }.toMap()
                }
            }
        }
    }

    /**
     * 把会话标记为「读到这里」。
     *
     * 节流一秒：正在看的会话每来一条消息都会调一次，没必要每条都写盘。
     */
    fun markRead(sessionId: String, at: Long = System.currentTimeMillis()) {
        if (sessionId.isBlank()) return
        val app = appContext ?: return
        val previous = _readAt.value[sessionId] ?: 0L
        if (at - previous < 1000L) return
        scope.launch {
            app.sessionReadDataStore.edit { prefs ->
                prefs[longPreferencesKey(KEY_PREFIX + sessionId)] = at
            }
        }
    }

    /** 会话是否还有没读过的内容；正在看的那个会话由调用方排除，不在这里判。 */
    fun isUnread(sessionId: String, updatedAt: Long): Boolean {
        if (sessionId.isBlank()) return false
        return (_readAt.value[sessionId] ?: 0L) < updatedAt
    }
}
