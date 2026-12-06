package com.aharou.feature.agent.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.agent.domain.suggestion.Suggestion
import com.aharou.feature.agent.domain.suggestion.SuggestionUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@HiltViewModel
class AboutYouViewModel @Inject constructor(
    private val useCase: SuggestionUseCase,
) : ViewModel() {

    data class UiState(
        val loading: Boolean = false,
        val memorySummary: String = "",
        val suggestions: List<Suggestion> = emptyList(),
        val error: String? = null,
        val enabled: Boolean = true,
        val githubConnected: Boolean? = null,
        val sessionId: String? = null,
        val projectRoot: String? = null,
    )

    private data class Target(val sessionId: String?, val projectRoot: String?)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    private val edits = Mutex()
    private var active: Target? = null
    private var observation: Job? = null
    private var generation: Job? = null
    private var pendingEnabled: Boolean? = null
    private var enableRequest = 0L

    private fun bind(target: Target) {
        if (active == target && observation?.isActive == true) return
        observation?.cancel()
        generation?.cancel()
        pendingEnabled = null
        enableRequest++
        active = target
        _state.value = UiState(sessionId = target.sessionId, projectRoot = target.projectRoot)
        checkGithub(target)
        observation = viewModelScope.launch {
            guarded(target) {
                useCase.observe(target.sessionId, target.projectRoot).collect { snapshot ->
                    if (active == target) _state.update {
                        it.copy(
                            memorySummary = snapshot.memorySummary,
                            suggestions = snapshot.suggestions,
                            enabled = pendingEnabled ?: snapshot.enabled,
                        )
                    }
                }
            }
        }
    }

    fun refresh(sessionId: String?, projectRoot: String?, force: Boolean = false) {
        val target = Target(sessionId, projectRoot)
        bind(target)
        checkGithub(target)
        if (generation?.isActive == true || !_state.value.enabled) return
        _state.update { it.copy(loading = true, error = null) }
        generation = viewModelScope.launch {
            try {
                guarded(target) {
                    if (!edits.withLock { active == target && _state.value.enabled }) return@guarded
                    // 打开推荐页先做一次轻量发布核对（5 分钟节流），不必用户手点刷新。
                    if (!force) useCase.refreshReleases(sessionId, projectRoot)
                    useCase.generate(sessionId, projectRoot, force)
                }
            } finally {
                if (active == target && coroutineContext[Job]?.isActive == true) {
                    _state.update { it.copy(loading = false) }
                }
            }
        }
    }

    fun feedback(id: String, value: Int) {
        val target = active ?: return
        if (value !in -1..1 || _state.value.suggestions.none { it.id == id }) return
        viewModelScope.launch {
            guarded(target) { edits.withLock { useCase.feedback(target.sessionId, target.projectRoot, id, value) } }
        }
    }

    fun setEnabled(sessionId: String?, projectRoot: String?, enabled: Boolean) {
        val target = Target(sessionId, projectRoot)
        bind(target)
        generation?.cancel()
        val previous = _state.value.enabled
        val request = ++enableRequest
        pendingEnabled = enabled
        _state.update { it.copy(loading = false, error = null, enabled = enabled) }
        viewModelScope.launch {
            guarded(target) {
                try {
                    val snapshot = edits.withLock { useCase.setEnabled(sessionId, projectRoot, enabled) }
                    if (active == target && request == enableRequest) {
                        pendingEnabled = null
                        if (enabled && snapshot.generation == 0L) refresh(sessionId, projectRoot)
                    }
                } finally {
                    if (active == target && request == enableRequest && pendingEnabled != null) {
                        pendingEnabled = null
                        _state.update { it.copy(enabled = previous) }
                    }
                }
            }
        }
    }

    fun dismiss(id: String, reasons: List<String>) {
        val target = active ?: return
        if (_state.value.suggestions.none { it.id == id }) return
        viewModelScope.launch { guarded(target) { edits.withLock { useCase.dismiss(target.sessionId, target.projectRoot, id, reasons) } } }
    }

    private fun checkGithub(target: Target) {
        val root = target.projectRoot?.takeIf { it.isNotBlank() } ?: return
        viewModelScope.launch {
            val available = runCatching { useCase.githubAvailable(root) }.getOrNull()
            if (active == target) _state.update { it.copy(githubConnected = available) }
        }
    }

    private suspend fun guarded(target: Target, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (active == target) _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
        }
    }
}
