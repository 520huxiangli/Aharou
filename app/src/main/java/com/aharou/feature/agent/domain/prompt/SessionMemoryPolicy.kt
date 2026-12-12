package com.aharou.feature.agent.domain.prompt

import android.content.Context
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.domain.memory.MemoryScope
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

enum class SessionMemoryMode {
    NORMAL, READ_ONLY, INDEPENDENT, GLOBAL_ONLY, PROJECT_ONLY;

    internal val allowedScope: MemoryScope?
        get() = when (this) {
            GLOBAL_ONLY -> MemoryScope.GLOBAL
            PROJECT_ONLY -> MemoryScope.PROJECT
            else -> null
        }

    internal val readsGlobal get() = this != INDEPENDENT && this != PROJECT_ONLY

    internal fun restrictedBy(parent: SessionMemoryMode): SessionMemoryMode = when {
        parent == NORMAL || this == parent -> this
        this == NORMAL || this == READ_ONLY -> parent
        parent == READ_ONLY -> this
        else -> INDEPENDENT
    }

    internal fun permits(action: String, scope: MemoryScope?, hasContent: Boolean): Boolean {
        if (this == NORMAL) return true
        if (this == INDEPENDENT || (scope != null && allowedScope != null && scope != allowedScope)) return false
        return when (action) {
            "list", "search", "read", "stats", "recall_test" -> true
            "core" -> readsGlobal && !hasContent
            else -> false
        }
    }
}

@Singleton
class SessionMemoryPolicy @Inject constructor(
    @param:ApplicationContext context: Context,
    private val sessions: ChatSessionDao,
) {
    private val prefs = context.getSharedPreferences("agent_session_memory", Context.MODE_PRIVATE)
    private val changes = MutableStateFlow(0L)
    private val injections = ConcurrentHashMap<String, MutableStateFlow<List<String>>>()
    private val parents = ConcurrentHashMap<String, String>()

    fun mode(sessionId: String?): SessionMemoryMode {
        if (sessionId.isNullOrBlank()) return SessionMemoryMode.NORMAL
        val value = prefs.getString(sessionId, null) ?: return SessionMemoryMode.NORMAL
        return SessionMemoryMode.entries.firstOrNull { it.name == value } ?: SessionMemoryMode.INDEPENDENT
    }

    @Synchronized
    fun setMode(sessionId: String, mode: SessionMemoryMode) {
        if (sessionId.isBlank() || this.mode(sessionId) == mode) return
        val edit = prefs.edit()
        if (mode == SessionMemoryMode.NORMAL) edit.remove(sessionId) else edit.putString(sessionId, mode.name)
        edit.apply()
        changes.value++
    }

    fun observe(sessionId: String): Flow<SessionMemoryMode> =
        changes.map { mode(sessionId) }.distinctUntilChanged()

    fun lastInjection(sessionId: String): Flow<List<String>> =
        injections.getOrPut(sessionId) { MutableStateFlow(emptyList()) }.asStateFlow()

    internal fun recordInjection(sessionId: String?, names: List<String>) {
        if (sessionId.isNullOrBlank()) return
        injections.getOrPut(sessionId) { MutableStateFlow(emptyList()) }.value = names.toList()
    }

    // 仅执行链在后台解析父子关系。缓存不可变的父 ID 而非模式，重启后或父会话改设置仍能继承。
    internal fun effectiveMode(sessionId: String?): SessionMemoryMode {
        var id = sessionId?.takeIf { it.isNotBlank() } ?: return SessionMemoryMode.NORMAL
        val visited = mutableSetOf<String>()
        var result = SessionMemoryMode.NORMAL
        while (visited.add(id)) {
            result = result.restrictedBy(mode(id))
            if (result == SessionMemoryMode.INDEPENDENT) return result
            val parent = parents[id] ?: try {
                val session = runBlocking { sessions.getById(id) } ?: return result
                session.parentId.orEmpty().also { parents[id] = it }
            } catch (_: Exception) {
                return SessionMemoryMode.INDEPENDENT
            }
            if (parent.isBlank()) return result
            id = parent
        }
        return SessionMemoryMode.INDEPENDENT
    }
}
