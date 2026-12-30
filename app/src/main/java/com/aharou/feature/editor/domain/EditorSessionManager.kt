package com.aharou.feature.editor.domain

import android.content.ComponentCallbacks2
import com.aharou.core.util.MemoryTrimmer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object EditorSessionManager {
    data class Snapshot(
        val content: String,
        val dirty: Boolean,
        val cursorLine: Int,
        val cursorColumn: Int,
        val scrollY: Int,
        val baselineContent: String = content,
        val baselineFingerprint: String? = null,
        val format: TextFileFormat = TextFileFormat()
    )

    private val sessions = mutableMapOf<String, Session>()

    init {
        MemoryTrimmer.register { level -> trim(level) }
    }

    @Synchronized
    fun trim(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
            level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) return
        val keepActiveClean = level < ComponentCallbacks2.TRIM_MEMORY_MODERATE
        val iter = sessions.entries.iterator()
        while (iter.hasNext()) {
            val session = iter.next().value
            session.trimCleanSnapshots(keepActive = keepActiveClean)
            if (session.isEmpty()) iter.remove()
        }
    }

    @Synchronized
    fun forWorkspace(identity: String): Session {
        require(identity.isNotBlank())
        return sessions.getOrPut(identity) { Session() }
    }

    class Session internal constructor() {
        private val _tabs = MutableStateFlow<List<String>>(emptyList())
        val tabs: StateFlow<List<String>> = _tabs.asStateFlow()
        private val _activePath = MutableStateFlow("")
        val activePath: StateFlow<String> = _activePath.asStateFlow()
        private val _snapshots = MutableStateFlow<Map<String, Snapshot>>(emptyMap())
        val snapshots: StateFlow<Map<String, Snapshot>> = _snapshots.asStateFlow()

        fun open(path: String) {
            if (path.isBlank()) return
            if (path !in _tabs.value) _tabs.value = _tabs.value + path
            _activePath.value = path
        }

        fun activate(path: String) {
            if (path in _tabs.value && _activePath.value != path) _activePath.value = path
        }

        fun close(path: String) {
            val remaining = _tabs.value.filterNot { it == path }
            _tabs.value = remaining
            _snapshots.value = _snapshots.value - path
            if (_activePath.value == path) _activePath.value = remaining.lastOrNull() ?: ""
        }

        fun snapshot(path: String): Snapshot? = _snapshots.value[path]

        fun saveSnapshot(path: String, snapshot: Snapshot) {
            _snapshots.value = _snapshots.value + (path to snapshot)
        }

        fun forget(path: String) {
            _snapshots.value = _snapshots.value - path
        }

        fun markSaved(path: String, content: String, fingerprint: String? = null, format: TextFileFormat? = null) {
            val snapshot = _snapshots.value[path] ?: return
            _snapshots.value = _snapshots.value + (path to snapshot.copy(
                baselineContent = content,
                baselineFingerprint = fingerprint,
                format = format ?: snapshot.format,
                dirty = snapshot.content != content
            ))
        }

        internal fun trimCleanSnapshots(keepActive: Boolean) {
            val active = _activePath.value
            val current = _snapshots.value
            if (current.isEmpty()) return
            val kept = current.filter { (path, snap) ->
                snap.dirty || (keepActive && path == active)
            }
            if (kept.size != current.size) {
                _snapshots.value = kept
            }
        }

        internal fun isEmpty(): Boolean = _tabs.value.isEmpty() && _snapshots.value.isEmpty()
    }
}
