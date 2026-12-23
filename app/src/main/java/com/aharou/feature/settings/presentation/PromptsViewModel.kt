package com.aharou.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.agent.domain.prompt.InjectionBlock
import com.aharou.feature.agent.domain.prompt.PromptAuxFragment
import com.aharou.feature.agent.domain.prompt.PromptFragment
import com.aharou.feature.agent.domain.prompt.PromptFragmentCatalog
import com.aharou.feature.agent.domain.prompt.PromptFragmentSource
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class InjectionBlockState(val block: InjectionBlock, val enabled: Boolean)

data class PromptsUiState(
    val fragments: List<PromptFragment> = emptyList(),
    val auxFragments: List<PromptAuxFragment> = emptyList(),
    val resetTargets: List<PromptFragment> = emptyList(),
    val blocks: List<InjectionBlockState> = emptyList(),
    val builtinDisabled: Boolean = false,
    val operationError: String? = null,
    val hasWorkspace: Boolean = false,
    val loading: Boolean = true,
    val projectRoot: String? = null,
    val orderRevision: Long = 0L
)

@HiltViewModel
class PromptsViewModel @Inject constructor(
    private val catalog: PromptFragmentCatalog,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {
    private val _state = MutableStateFlow(PromptsUiState())
    val state: StateFlow<PromptsUiState> = _state.asStateFlow()
    private val operations = Mutex()

    init {
        viewModelScope.launch {
            workspaceRepository.current.collect { operations.withLock { reload() } }
        }
    }

    fun refresh() {
        viewModelScope.launch { operations.withLock { reload() } }
    }

    private suspend fun reload(error: String? = null) {
        val root = workspaceRepository.currentPath()
        _state.update { it.copy(loading = true) }
        if (root != state.value.projectRoot) {
            _state.value = PromptsUiState(orderRevision = state.value.orderRevision + 1)
        }
        val loaded = try {
            withContext(Dispatchers.IO) {
                val disabled = catalog.disabledBlocks()
                val fragments = catalog.list(root)
                PromptsUiState(
                    fragments = fragments,
                    resetTargets = catalog.resetTargets(root, fragments),
                    auxFragments = catalog.auxFragments(root),
                    blocks = InjectionBlock.values().map { InjectionBlockState(it, it.key !in disabled) },
                    builtinDisabled = catalog.isBuiltinDisabled(),
                    hasWorkspace = root.isNotBlank(), projectRoot = root, loading = false,
                    operationError = error, orderRevision = state.value.orderRevision + 1
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            _state.update { it.copy(loading = false, projectRoot = root, operationError = "read", orderRevision = it.orderRevision + 1) }
            return
        }
        if (root == workspaceRepository.currentPath()) _state.value = loaded
        else _state.value = PromptsUiState(loading = false, operationError = "read")
    }

    // 写入与回读按提交顺序执行，旧的刷新结果不能盖掉刚保存的列表。
    private fun change(
        action: String,
        root: String? = state.value.projectRoot,
        onResult: (Boolean) -> Unit = {},
        write: (String?) -> Boolean
    ) {
        viewModelScope.launch {
            operations.withLock {
                val saved = try {
                    withContext(Dispatchers.IO) {
                        root.orEmpty() == workspaceRepository.currentPath() && write(root)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                reload(if (saved) null else action)
                onResult(saved)
            }
        }
    }

    fun saveFragment(
        number: Int, title: String, scope: PromptFragmentSource, content: String,
        previousNumber: Int? = null, expected: PromptFragment? = null,
        projectRoot: String? = state.value.projectRoot, onResult: (Boolean) -> Unit = {}
    ) = change("save", projectRoot, onResult) { root ->
        (scope != PromptFragmentSource.PROJECT || !root.isNullOrBlank()) &&
            (previousNumber == null || expected != null) &&
            catalog.saveOverride(number, title, content, root, scope, previousNumber, expected)
    }

    fun deleteFragments(
        projectRoot: String?, targets: List<PromptFragment>, reset: Boolean = false,
        onResult: (Boolean) -> Unit = {}
    ) = change("delete", projectRoot, onResult) { root ->
        catalog.deleteOverrides(root, targets, reset)
    }

    // 顺序文件保存完整编号集合，关闭的条目仍要保留位置。
    fun reorderFragments(reordered: List<PromptFragment>) = change("reorder") { root ->
        catalog.reorder(reordered, root)
    }

    fun setBuiltinDisabled(disabled: Boolean) = change("toggle") { catalog.setBuiltinDisabled(disabled) }

    fun setFragmentEnabled(number: Int, enabled: Boolean) = change("toggle") { root ->
        catalog.setFragmentEnabled(number, enabled, root)
    }

    fun setAuxEnabled(name: String, enabled: Boolean) = change("toggle") { root ->
        catalog.setAuxEnabled(name, enabled, root)
    }

    fun setBlockEnabled(block: InjectionBlock, enabled: Boolean) = change("toggle") {
        catalog.setBlockEnabled(block, enabled)
    }

    fun saveAuxFragment(
        name: String, content: String, expected: PromptAuxFragment, projectRoot: String?, onResult: (Boolean) -> Unit
    ) = change("save", projectRoot, onResult) { root ->
        val target = if (root.isNullOrBlank()) PromptFragmentSource.GLOBAL else PromptFragmentSource.PROJECT
        catalog.saveAuxOverride(name, content, root, target, expected)
    }
}
