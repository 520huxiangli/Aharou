package com.aharou.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.feature.agent.domain.rule.RuleFileRepository
import com.aharou.feature.agent.domain.rule.RuleFiles
import com.aharou.feature.agent.domain.rule.RuleRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 规则页保存的是哪一份（用于按钮态与提示文案，两份共用一个页面）。 */
enum class RuleScope { GLOBAL, PROJECT }

/** 片段保存失败的原因，界面据此给具体提示。 */
enum class FragmentError { INVALID_NAME, DUPLICATE, IO, CONFLICT }

/** 正在编辑的对象：[fragment] 为 null 表示主规则文件，否则是 `rules.d` 下的片段；[isNew] 只对片段有意义。 */
data class RuleEditTarget(
    val scope: RuleScope,
    val fragment: String? = null,
    val isNew: Boolean = false
)

/**
 * 规则页状态：列表视图看全局 / 项目两份主规则与各自的 `rules.d` 片段，
 * 进入编辑后 [editing] 非空，编辑内容放在 [editingContent]。
 *
 * 文件内容只在 [RulesViewModel.refresh] 与打开编辑时读；编辑中的文本留在界面本地，保存才写盘。
 */
data class RulesUiState(
    val global: RuleFileRepository.RuleDocument? = null,
    val project: RuleFileRepository.RuleDocument? = null,
    /** 按需规则块（内置 + `~/.aharou/rules` 覆盖），列表里可单条开关与改正文。 */
    val builtin: List<RuleRepository.RuleEntry> = emptyList(),
    val hasWorkspace: Boolean = false,
    val loading: Boolean = true,
    val openFailed: Boolean = false,
    val largeFragment: Long? = null,
    val builtinFailed: Boolean = false,
    val editing: RuleEditTarget? = null,
    val editingContent: String = "",
    val editingName: String = "",
    val saving: Boolean = false,
    val closing: Boolean = false,
    val fragmentError: FragmentError? = null
)

@HiltViewModel
class RulesViewModel @Inject constructor(
    private val rules: RuleFileRepository,
    private val ruleRepository: RuleRepository,
    private val workspaceRepository: WorkspaceRepository
) : ViewModel() {

    private val _state = MutableStateFlow(RulesUiState())
    val state: StateFlow<RulesUiState> = _state.asStateFlow()

    private var revision = 0L
    private var base: RuleFileRepository.EditBase? = null
    private var debounce: Job? = null
    private var deleting = false
    private var detachedFailure: ((FragmentError) -> Unit)? = null

    init {
        refresh()
    }

    fun refresh() {
        if (state.value.editing != null) return
        val request = ++revision
        viewModelScope.launch {
            val root = workspaceRepository.currentPath()
            val loaded = withContext(Dispatchers.IO) {
                RulesUiState(
                    global = runCatching { rules.readGlobal(forEditor = true) }.getOrNull(),
                    project = runCatching { rules.readProject(root, forEditor = true) }.getOrNull(),
                    builtin = ruleRepository.listAllRules(forEditor = true),
                    hasWorkspace = root.isNotBlank(),
                    loading = false
                )
            }
            if (request == revision) _state.value = loaded.copy(builtinFailed = state.value.builtinFailed)
        }
    }

    /** 打开主规则编辑页（与记忆条目一样，点列表项进详情）。 */
    fun openRule(scope: RuleScope) {
        val document = documentOf(scope) ?: return
        if (document.tooLargeBytes != null || state.value.editing != null) return
        val dir = File(document.path).parentFile ?: return
        val name = document.fileName.takeIf { document.exists }
        openEditor(RuleEditTarget(scope), dir, name)
    }

    /** 按需规则的单条开关：关掉后不再进提示词清单，`loadRule` 也取不到正文。 */
    fun setBuiltinEnabled(name: String, enabled: Boolean) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { ruleRepository.setEnabled(name, enabled) }
            _state.update { it.copy(builtinFailed = !ok) }
            refresh()
        }
    }

    /** 按需规则的正文修改：写成 `~/.aharou/rules/<名称>.md` 覆盖内置版本。 */
    fun saveBuiltinOverride(name: String, content: String, done: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { ruleRepository.saveOverride(name, content) }
            done(ok)
            if (ok) refresh()
        }
    }

    /** 新建一条用户自己的按需规则；名字不合法时不写盘，由界面提示重输。 */
    fun builtinNameError(name: String): FragmentError? = when {
        !ruleRepository.isValidName(name) -> FragmentError.INVALID_NAME
        state.value.builtin.any { it.name.equals(name, ignoreCase = true) } -> FragmentError.DUPLICATE
        else -> null
    }

    fun createBuiltinRule(name: String, done: (FragmentError?) -> Unit) {
        builtinNameError(name)?.let { done(it); return }
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                when {
                    ruleRepository.createRule(name, "") -> null
                    ruleRepository.listAllRules(forEditor = true).any { it.name.equals(name, true) } -> FragmentError.DUPLICATE
                    else -> FragmentError.IO
                }
            }
            done(error)
            refresh()
        }
    }

    /** 删除用户侧的规则文件：用户新增的整体消失，覆盖内置的恢复内置版本。 */
    fun deleteBuiltinRule(name: String, done: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { ruleRepository.deleteUserRule(name) }
            done(ok)
            if (ok) refresh()
        }
    }

    fun openFragment(scope: RuleScope, name: String) {
        if (state.value.editing != null) return
        openEditor(RuleEditTarget(scope, name), dirOf(scope) ?: return, name)
    }

    private fun openEditor(target: RuleEditTarget, dir: File, name: String?) {
        if (state.value.loading) return
        val request = ++revision
        viewModelScope.launch {
            val read = withContext(Dispatchers.IO) {
                runCatching { rules.editBase(dir, target.fragment == null, name) }
            }
            if (request != revision) return@launch
            val original = read.getOrElse { error ->
                _state.update { it.copy(openFailed = true, largeFragment = (error as? RuleFiles.TooLarge)?.size) }
                return@launch
            }
            begin(target, original)
        }
    }

    fun startNewFragment(scope: RuleScope) {
        val dir = dirOf(scope) ?: return
        begin(RuleEditTarget(scope, isNew = true), RuleFileRepository.EditBase(dir, false, null, null, null))
    }

    private fun begin(target: RuleEditTarget, original: RuleFileRepository.EditBase) {
        if (state.value.editing != null || state.value.loading) return
        revision++
        detachedFailure = null
        base = original
        _state.update {
            it.copy(editing = target, editingName = target.fragment.orEmpty(), editingContent = original.content.orEmpty(),
                fragmentError = null, openFailed = false, largeFragment = null)
        }
    }

    fun updateDraft(name: String? = null, content: String? = null) {
        val current = state.value
        if (current.editing == null || current.closing) return
        _state.value = current.copy(editingName = name ?: current.editingName,
            editingContent = content ?: current.editingContent, fragmentError = null)
        debounce?.cancel()
        debounce = viewModelScope.launch {
            delay(600L)
            flush()
        }
    }

    fun closeEdit() = finish(delete = false)

    fun onEditorAttached() {
        detachedFailure = null
    }

    fun onEditorDetached(onFailure: (FragmentError) -> Unit) {
        if (base == null) return
        detachedFailure = onFailure
        closeEdit()
    }

    override fun onCleared() {
        closeEdit()
        super.onCleared()
    }

    fun deleteEditing() = finish(delete = true)

    private fun finish(delete: Boolean) {
        if (base == null || state.value.closing || (delete && base?.name == null)) return
        debounce?.cancel()
        deleting = delete
        _state.update { it.copy(closing = true) }
        flush()
    }

    fun discardDraft() {
        if (!state.value.saving && state.value.fragmentError != null) {
            deleting = true
            leave()
        }
    }

    private fun leave() {
        debounce?.cancel()
        base = null
        deleting = false
        detachedFailure = null
        _state.update { it.copy(editing = null, editingContent = "", editingName = "", fragmentError = null,
            saving = false, closing = false, loading = true) }
        refresh()
    }

    private fun fail(error: FragmentError) {
        deleting = false
        _state.update { it.copy(saving = false, closing = false, fragmentError = error) }
        detachedFailure?.invoke(error)
        detachedFailure = null
    }

    // 同一编辑会话只允许一个写入在途；返回和删除等待它结束，再按新基线处理最后一次输入。
    private fun flush() {
        val original = base ?: return
        val draft = state.value
        val target = draft.editing ?: return
        if (draft.saving) return
        val delete = deleting
        val raw = draft.editingName
        val name = if (raw.endsWith(".md")) raw else "$raw.md"
        if (!delete) {
            val unchangedName = original.main || name == original.name || (original.name == null && raw.isEmpty())
            if (unchangedName && draft.editingContent == original.content.orEmpty()) {
                if (draft.closing) leave()
                return
            }
            if (!original.main && name != original.name && !rules.isValidFragmentName(name)) {
                fail(FragmentError.INVALID_NAME)
                return
            }
        }
        _state.update { it.copy(saving = true, fragmentError = null) }
        // 离页时 viewModelScope 可能已经取消，在途写入和最后一次补存必须共用同一条串行链。
        CoroutineScope(Dispatchers.Main.immediate).launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    rules.commitEdit(original, name, draft.editingContent, delete) {
                        if (target.scope == RuleScope.PROJECT &&
                            File(workspaceRepository.currentPath()).canonicalFile != original.dir.canonicalFile
                        ) throw RuleFileRepository.Conflict()
                    }
                }
            }
            if (base !== original) return@launch
            val saved = result.getOrElse { error ->
                val reason = when (error) {
                    is RuleFileRepository.Conflict -> FragmentError.CONFLICT
                    is java.nio.file.FileAlreadyExistsException -> FragmentError.DUPLICATE
                    else -> FragmentError.IO
                }
                val current = state.value
                if (!delete && (deleting || current.editingName != raw || current.editingContent != draft.editingContent)) {
                    _state.update { it.copy(saving = false) }
                    flush()
                } else {
                    fail(reason)
                }
                return@launch
            }
            if (delete) {
                leave()
                return@launch
            }
            base = saved
            _state.update { current ->
                current.copy(saving = false, editing = if (original.main) target else target.copy(fragment = name, isNew = false))
            }
            val latest = state.value
            if (latest.closing || latest.editingContent != draft.editingContent || latest.editingName != raw) flush()
        }
    }

    private fun documentOf(scope: RuleScope): RuleFileRepository.RuleDocument? = when (scope) {
        RuleScope.GLOBAL -> _state.value.global
        RuleScope.PROJECT -> _state.value.project
    }

    private fun dirOf(scope: RuleScope): File? = documentOf(scope)?.let { File(it.path).parentFile }
}
