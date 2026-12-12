package com.aharou.feature.agent.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.WorkspaceSearchEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * 侧边栏「文件」Tab 的工作区搜索：关键词防抖后交给 [WorkspaceSearchEngine]，
 * 结果按文件分组由 UI 完成（与「会话」Tab 的搜索同一套交互：输入即出结果、点击跳转）。
 *
 * 独立成一个 ViewModel（而不是塞进 [AIAgentViewModel]）是为了不碰行数棘轮基线文件，
 * 搜索本身也不依赖会话状态：搜索根就是当前工作区。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FileSearchViewModel @Inject constructor(
    private val engine: WorkspaceSearchEngine,
    private val workspaces: WorkspaceRepository,
) : ViewModel() {

    private companion object {
        /** 输入停顿多久才真正发起搜索：与 VS Code 的 searchOnTypeDebouncePeriod 同值（300ms）。 */
        const val DEBOUNCE_MS = 300L
    }

    private val _query = MutableStateFlow("")

    /** 输入框里的原始关键词（可能还没触发搜索）。 */
    val query: StateFlow<String> = _query.asStateFlow()

    val state: StateFlow<FileSearchState> = combine(workspaces.current, _query) { workspace, raw ->
        workspace?.path.orEmpty() to raw
    }
        .distinctUntilChanged()
        .flatMapLatest { (path, raw) ->
            val keyword = raw.trim()
            if (keyword.isEmpty() || path.isBlank()) {
                flowOf(FileSearchState(query = raw))
            } else {
                flow {
                    emit(FileSearchState(query = raw, loading = true, workspacePath = path))
                    // 防抖只延迟下一次扫描，不能延迟取消上一次搜索。
                    delay(DEBOUNCE_MS)
                    if (workspaces.current.value?.path != path) return@flow
                    val result = engine.search(keyword)
                    if (workspaces.current.value?.path != path) return@flow
                    emit(
                        FileSearchState(
                            query = raw,
                            workspacePath = path,
                            hits = result.hits,
                            truncated = result.truncated
                        )
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, FileSearchState())

    fun isCurrent(result: FileSearchState): Boolean =
        result == state.value && result.query == _query.value && result.workspacePath == workspaces.current.value?.path

    fun updateQuery(value: String) {
        _query.value = value
    }

    fun clear() {
        _query.value = ""
    }
}
