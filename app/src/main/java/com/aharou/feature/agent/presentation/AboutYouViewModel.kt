package com.aharou.feature.agent.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.agent.domain.suggestion.Suggestion
import com.aharou.feature.agent.domain.suggestion.IndependentSuggestions
import com.aharou.feature.agent.domain.suggestion.CareSettings
import com.aharou.feature.agent.domain.suggestion.CarePreferences
import com.aharou.feature.agent.domain.suggestion.visibleSuggestions
import com.aharou.feature.agent.domain.suggestion.SuggestionUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@HiltViewModel
class AboutYouViewModel @Inject constructor(
    private val useCase: SuggestionUseCase,
    private val independent: IndependentSuggestions,
    private val care: CareSettings,
) : ViewModel() {

    data class UiState(
        val loading: Boolean = false,
        val memorySummary: String = "",
        val suggestions: List<Suggestion> = emptyList(),
        val hiddenTopics: Set<String> = emptySet(),
        val subscriptions: List<String> = emptyList(),
        val calendarEnabled: Boolean = false,
        val sourceErrors: Set<String> = emptySet(),
        val sourceLoading: Boolean = false,
        val ready: Boolean = false,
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
    private val live = MutableStateFlow(emptyList<Suggestion>())
    private val agenda = MutableStateFlow(emptyList<Suggestion>())
    private var sourcesJob: Job? = null
    private var pendingEnabled: Boolean? = null
    private var enableRequest = 0L

    private fun bind(target: Target) {
        if (active == target && observation?.isActive == true) return
        observation?.cancel()
        generation?.cancel()
        pendingEnabled = null
        enableRequest++
        sourcesJob?.cancel()
        live.value = emptyList()
        agenda.value = emptyList()
        active = target
        _state.value = UiState(sessionId = target.sessionId, projectRoot = target.projectRoot)
        observation = viewModelScope.launch {
            guarded(target) {
                combine(useCase.observe(target.sessionId, target.projectRoot), live, agenda) { feed, work, calendar ->
                    feed.copy(suggestions = feed.visibleSuggestions(work, calendar))
                }.collect { snapshot ->
                    if (active == target) _state.update {
                        it.copy(
                            memorySummary = snapshot.memorySummary,
                            suggestions = snapshot.suggestions,
                            hiddenTopics = snapshot.hiddenTopics,
                            ready = true, subscriptions = snapshot.subscriptions, calendarEnabled = snapshot.calendarEnabled,
                            enabled = pendingEnabled ?: snapshot.enabled,
                        )
                    }
                }
            }
        }
    }

    val carePreferences = care.flow

    fun saveSources(text: String, calendar: Boolean, preferences: CarePreferences) {
        val target = active ?: return
        val session = target.sessionId ?: return
        val root = target.projectRoot ?: return
        viewModelScope.launch {
            guarded(target) {
                useCase.sources(session, root, text, calendar)
                care.update { preferences }
            }
        }
    }

    fun leaveSources() {
        sourcesJob?.cancel()
        agenda.value = emptyList()
        live.value = emptyList()
        _state.update { it.copy(sourceLoading = false) }
    }

    fun enterSources(session: String, root: String) {
        val target = Target(session, root)
        if (active != target || !_state.value.enabled) return
        sourcesJob?.cancel()
        sourcesJob = viewModelScope.launch {
            guarded(target) {
                if (!independent.owns(session, root)) return@guarded
                useCase.observe(session, root).map { Triple(it.enabled, it.enableRevision, it.subscriptions to it.calendarEnabled) }
                    .distinctUntilChanged().collectLatest { (enabled, revision, prefs) -> coroutineScope {
                        agenda.value = emptyList()
                        live.value = emptyList()
                        if (!enabled) return@coroutineScope
                        _state.update { it.copy(sourceErrors = emptySet(), sourceLoading = prefs.first.isNotEmpty()) }
                        launch {
                            try {
                                coroutineScope {
                                    prefs.first.forEach { url -> launch {
                                        val cards = independent.articles(url)
                                        if (cards == null) _state.update { it.copy(sourceErrors = it.sourceErrors + url) }
                                        else useCase.updateArticles(session, root, url, cards, revision)
                                    } }
                                }
                            } finally {
                                if (active == target && coroutineContext[Job]?.isActive == true) _state.update { it.copy(sourceLoading = false) }
                            }
                        }
                        if (prefs.second) launch {
                            guarded(target) { agenda.value = independent.calendar() }
                        }
                        independent.work(session, root).catch { e ->
                            if (active == target) _state.update { it.copy(error = e.javaClass.simpleName) }
                        }.collect { if (active == target) live.value = it }
                    } }
            }
        }
    }

    fun refresh(sessionId: String?, projectRoot: String?, force: Boolean = false) {
        val target = Target(sessionId, projectRoot)
        bind(target)
        if (force && sessionId != null && projectRoot != null) enterSources(sessionId, projectRoot)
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

    fun acknowledge(ids: Set<String>) {
        val target = active ?: return
        viewModelScope.launch { guarded(target) { edits.withLock { useCase.acknowledge(target.sessionId, target.projectRoot, ids) } } }
    }

    fun restoreTopic(topic: String) {
        val target = active ?: return
        viewModelScope.launch { guarded(target) { edits.withLock { useCase.restoreTopic(target.sessionId, target.projectRoot, topic) } } }
    }

    fun dismiss(id: String, reasons: List<String>, hideTopic: Boolean) {
        val target = active ?: return
        val card = _state.value.suggestions.firstOrNull { it.id == id } ?: return
        viewModelScope.launch { guarded(target) { edits.withLock { useCase.dismiss(target.sessionId, target.projectRoot, id, reasons, hideTopic, card) } } }
    }

    fun onConnectorsClosed() {
        val target = active ?: return
        if (_state.value.enabled) checkGithub(target)
    }

    private var githubCheck: Job? = null

    private fun checkGithub(target: Target) {
        githubCheck?.cancel()
        val root = target.projectRoot?.takeIf { it.isNotBlank() } ?: return
        githubCheck = viewModelScope.launch {
            val available = runCatching { useCase.githubAvailable(root) }.getOrNull()
            if (active == target && coroutineContext[Job]?.isActive == true) {
                _state.update { it.copy(githubConnected = available) }
            }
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
