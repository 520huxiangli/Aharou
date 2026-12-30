package com.aharou.feature.editor.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.editor.data.EditorSettings
import com.aharou.feature.editor.data.EditorSettingsRepository
import com.aharou.feature.editor.domain.EditorSessionManager
import com.aharou.feature.editor.domain.FileEncoding
import com.aharou.feature.editor.domain.TextFileFormat
import com.aharou.feature.editor.domain.TextMateSetup
import com.aharou.feature.editor.lsp.DefinitionTarget
import com.aharou.feature.editor.lsp.EditorLspManager
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.FileReadTooLargeException
import com.aharou.feature.workspace.domain.sha256Fingerprint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.charset.CharacterCodingException
import javax.inject.Inject

sealed interface EditorUiState {
    data object Loading : EditorUiState
    data class Success(
        val content: String,
        val scopeName: String?,
        val path: String,
        val fingerprint: String,
        val format: TextFileFormat = TextFileFormat()
    ) : EditorUiState {
        fun restore(snapshot: EditorSessionManager.Snapshot?): EditorSessionManager.Snapshot {
            if (snapshot?.dirty == true) return snapshot
            return EditorSessionManager.Snapshot(
                content, false, snapshot?.cursorLine ?: 1, snapshot?.cursorColumn ?: 1,
                snapshot?.scrollY ?: 0, baselineFingerprint = fingerprint, format = format
            )
        }
    }
    data class TooLarge(val sizeBytes: Long) : EditorUiState
    data object Binary : EditorUiState
    data class Error(val detail: String?) : EditorUiState
}

@HiltViewModel
class CodeEditorViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileAccess: FileAccessProvider,
    private val editorSettings: EditorSettingsRepository,
    private val editorLspManager: EditorLspManager,
    private val versions: FileVersionRegistry,
    private val workspaceIdentity: EditorWorkspaceIdentity,
    private val fileChangeHub: com.aharou.core.watch.FileChangeHub
) : ViewModel() {
    private data class DocumentKey(val root: String, val path: String)
    private data class Binding(val root: String, val identity: String, val generation: Long, val access: FileAccessProvider)

    private val _uiState = MutableStateFlow<EditorUiState>(EditorUiState.Loading)
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()
    private val _documentVersion = MutableStateFlow(0)
    val documentVersion: StateFlow<Int> = _documentVersion.asStateFlow()
    private val _saveEvents = Channel<SaveResult>(Channel.BUFFERED)
    val saveEvents = _saveEvents.receiveAsFlow()
    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()
    val settings: StateFlow<EditorSettings> = editorSettings.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EditorSettings())

    private var binding: Binding? = null
    private var generation = 0L
    private var requestId = 0L
    private var loadId = 0L
    private var currentPath: String? = null
    private val loadedStates = DocumentCache()
    private val baselines = mutableMapOf<DocumentKey, EditorFileBaseline>()
    private val pendingSaves = mutableSetOf<EditorSaveRequest>()
    private val writeMutex = Mutex()

    private val _externalReload = MutableStateFlow(0)
    /** 外部（AI 或其他入口）改了当前文件时自增，界面在无未保存改动时据此重载。 */
    val externalReload: StateFlow<Int> = _externalReload.asStateFlow()
    private var watchJob: kotlinx.coroutines.Job? = null
    @Volatile private var lastSelfWriteAt = 0L

    private fun watchFile(path: String) {
        watchJob?.cancel()
        watchJob = viewModelScope.launch {
            fileChangeHub.watchWorkspace(recursive = true).collect { batch ->
                val touched = batch.changes.any { it.containerPath.endsWith(path) || it.hostPath.endsWith(path) }
                // 自己保存也会产生变更，窗口内忽略，避免把自己写当成外部改动
                if (touched && System.currentTimeMillis() - lastSelfWriteAt > 1500) _externalReload.value++
            }
        }
    }

    /** 丢掉缓存后重新读取：只在界面没有未保存改动时调用。 */
    fun forceReload(path: String) {
        val bound = binding ?: return
        val key = DocumentKey(bound.identity, path)
        loadedStates.remove(key)
        baselines.remove(key)
        if (currentPath == path) currentPath = null
        load(path)
    }

    fun bindWorkspace(root: String, identity: String): Long {
        require(root.isNotBlank())
        binding?.takeIf { it.root == root && it.identity == identity }?.let { return it.generation }
        binding = Binding(root, identity, ++generation, fileAccess.forWorkspace(root))
        currentPath = null
        loadId++
        _uiState.value = EditorUiState.Loading
        _saving.value = false
        return generation
    }

    fun unbindWorkspace(generation: Long) {
        if (binding?.generation != generation) return
        binding = null
        currentPath = null
        loadId++
        _uiState.value = EditorUiState.Loading
        _saving.value = false
    }

    fun isShowing(root: String, identity: String, path: String): Boolean =
        binding?.let { it.root == root && it.identity == identity && currentPath == path } == true

    fun accepts(request: EditorSaveRequest): Boolean =
        binding?.let { it.identity == request.workspaceIdentity && it.generation == request.generation } == true

    fun createSaveRequest(path: String, content: String): EditorSaveRequest? {
        val bound = binding ?: return null
        val baseline = baselines[DocumentKey(bound.identity, path)]
        if (currentPath == path && _uiState.value !is EditorUiState.Success) return null
        return EditorSaveRequest(bound.root, bound.identity, bound.generation, ++requestId, path, content, baseline)
    }

    internal fun savedBaseline(identity: String, path: String): EditorUiState.Success? {
        val key = DocumentKey(identity, path)
        // 恢复草稿后，磁盘缓存可能已是别人的新版本，不能拿它替换草稿的保存基准。
        val baseline = baselines[key] ?: return null
        return (loadedStates[key] as? EditorUiState.Success)?.takeIf {
            it.fingerprint == baseline.fingerprint && it.format == baseline.format
        }
    }

    private class DocumentCache {
        private val entries = LinkedHashMap<DocumentKey, EditorUiState>(8, 0.75f, true)
        private var chars = 0L

        operator fun get(key: DocumentKey): EditorUiState? = entries[key]

        operator fun set(key: DocumentKey, state: EditorUiState) {
            remove(key)
            entries[key] = state
            chars += weightOf(state)
            while (entries.size > 8 || chars > 8L * 1024 * 1024) {
                val eldest = entries.keys.firstOrNull() ?: break
                remove(eldest)
            }
        }

        fun remove(key: DocumentKey): EditorUiState? = entries.remove(key)?.also { chars -= weightOf(it) }

        private fun weightOf(state: EditorUiState): Long =
            if (state is EditorUiState.Success) state.content.length.toLong() else 0L
    }

    val lspRevision get() = editorLspManager.serverRevision

    suspend fun attachLsp(editor: CodeEditor, wrapper: Language): Boolean {
        val path = currentPath ?: return false
        return editorLspManager.attach(editor, path, wrapper)
    }

    suspend fun detachLsp(editor: CodeEditor, path: String) {
        editorLspManager.detach(editor, path)
    }

    suspend fun findDefinition(editor: CodeEditor): DefinitionTarget? {
        val path = currentPath ?: return null
        val cursor = editor.cursor
        return editorLspManager.findDefinition(path, cursor.leftLine, cursor.leftColumn)
    }

    fun displayPath(path: String): String = editorLspManager.displayPath(path)

    fun load(path: String) {
        val bound = binding ?: return
        if (currentPath == path) return
        currentPath = path
        watchFile(path)
        val key = DocumentKey(bound.identity, path)
        val loading = ++loadId
        // 后台标签不在监听范围内，只有带未保存草稿时才可直接复用旧基线。
        if (EditorSessionManager.forWorkspace(bound.identity).snapshot(path)?.dirty == true) {
            loadedStates[key]?.let { cached ->
                showDocument(key, cached)
                return
            }
        }
        _uiState.value = EditorUiState.Loading
        viewModelScope.launch {
            val state = withContext(Dispatchers.IO) {
                try {
                    check(workspaceIdentity.matches(bound.root, bound.identity))
                    readDocument(bound.access, path)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FileLogger.w(TAG, "打开文件失败: $path", e)
                    EditorUiState.Error(e.message)
                }
            }
            if (binding !== bound || loading != loadId) return@launch
            if (state is EditorUiState.Success) {
                loadedStates[key] = state
                versions.recordExternal(bound.access.toDisplayPath(path), state.fingerprint)
            }
            showDocument(key, state)
        }
    }

    private fun showDocument(key: DocumentKey, state: EditorUiState) {
        if (state is EditorUiState.Success) {
            val restored = state.restore(EditorSessionManager.forWorkspace(key.root).snapshot(key.path))
            baselines[key] = EditorFileBaseline(restored.baselineFingerprint, restored.format)
        } else {
            baselines.remove(key)
            loadedStates.remove(key)
        }
        _uiState.value = state
        _documentVersion.value++
    }

    private fun readDocument(access: FileAccessProvider, path: String): EditorUiState {
        if (!access.exists(path) || !access.isFile(path)) return EditorUiState.Error(null)
        val size = access.fileSize(path)
        if (size > MAX_EDITABLE_BYTES) return EditorUiState.TooLarge(size)
        val bytes = try {
            access.readBytes(path, MAX_EDITABLE_BYTES)
        } catch (e: FileReadTooLargeException) {
            return EditorUiState.TooLarge(maxOf(e.maxBytes + 1, access.fileSize(path)))
        }
        if (looksBinary(bytes)) return EditorUiState.Binary
        val decoded = FileEncoding.decode(bytes)
        TextMateSetup.ensureInitialized(context)
        val scope = TextMateSetup.scopeNameFor(path)
        return EditorUiState.Success(decoded.text, scope, path, sha256Fingerprint(bytes), decoded.format)
    }

    fun save(request: EditorSaveRequest) = submitSave(request, force = false)

    fun saveForce(request: EditorSaveRequest) = submitSave(request, force = true)

    private fun submitSave(request: EditorSaveRequest, force: Boolean) {
        val bound = binding?.takeIf { accepts(request) } ?: return
        if (!pendingSaves.add(request)) return
        _saving.value = true
        viewModelScope.launch {
            try {
                writeMutex.withLock {
                    val key = DocumentKey(bound.identity, request.path)
                    val baseline = request.baseline
                    val format = baseline?.format ?: TextFileFormat()
                    val result = withContext(Dispatchers.IO) {
                        try {
                            check(workspaceIdentity.matches(bound.root, bound.identity))
                            val current = if (!force && baseline != null) {
                                bound.access.readBytes(request.path, MAX_EDITABLE_BYTES)
                            } else null
                            if (current != null && sha256Fingerprint(current) != baseline?.fingerprint) {
                                if (looksBinary(current)) throw CharacterCodingException()
                                SaveResult.Conflict(request, FileEncoding.decode(current).text) to null
                            } else {
                                val bytes = format.encode(request.content)
                                check(workspaceIdentity.matches(bound.root, bound.identity))
                                bound.access.writeBytes(request.path, bytes)
                                SaveResult.Success(request) to sha256Fingerprint(bytes)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            FileLogger.w(TAG, "保存文件失败: ${request.path}", e)
                            SaveResult.Error(request, e.message) to null
                        }
                    }
                    // 同一路径可能在写入期间重载。旧结果不能重置新文档的草稿，也不能弹出旧冲突。
                    if (binding === bound && baselines[key] !== baseline) return@withLock
                    if (binding === bound && result.first is SaveResult.Success) {
                        lastSelfWriteAt = System.currentTimeMillis()
                        val fingerprint = checkNotNull(result.second)
                        EditorSessionManager.forWorkspace(bound.identity).markSaved(request.path, request.content, fingerprint, format)
                        val saved = EditorUiState.Success(request.content,
                            (loadedStates[key] as? EditorUiState.Success)?.scopeName, request.path, fingerprint, format)
                        loadedStates[key] = saved
                        baselines[key] = EditorFileBaseline(fingerprint, format)
                        versions.recordExternal(bound.access.toDisplayPath(request.path), fingerprint)
                        if (currentPath == key.path) _uiState.value = saved
                    }
                    _saveEvents.send(result.first)
                }
            } finally {
                pendingSaves.remove(request)
                _saving.value = pendingSaves.any { accepts(it) }
            }
        }
    }

    fun reloadFromDisk(path: String) {
        val bound = binding ?: return
        val key = DocumentKey(bound.identity, path)
        loadedStates.remove(key)
        baselines.remove(key)
        if (currentPath == path) {
            currentPath = null
            load(path)
        }
    }

    private companion object {
        const val TAG = "CodeEditorViewModel"
        const val MAX_EDITABLE_BYTES = 2L * 1024 * 1024
        const val BINARY_SNIFF_BYTES = 8000

        fun looksBinary(bytes: ByteArray): Boolean {
            val marked = FileEncoding.bomEncoding(bytes)
            val limit = minOf(bytes.size, BINARY_SNIFF_BYTES)
            if (marked == FileEncoding.UTF_16_LE || marked == FileEncoding.UTF_16_BE) {
                for (i in 2 until limit - 1 step 2) {
                    if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0) return true
                }
                return false
            }
            for (i in 0 until limit) {
                if (bytes[i].toInt() == 0) return true
            }
            return false
        }
    }
}
