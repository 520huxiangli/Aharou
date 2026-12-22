package com.aharou.feature.git.presentation

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import com.aharou.feature.git.domain.CloneProgress
import com.aharou.feature.git.domain.GitCommandFailureException
import com.aharou.feature.git.domain.GitErrorMessage
import com.aharou.feature.git.domain.GitOperationTarget
import com.aharou.feature.git.domain.GitRepository
import com.aharou.feature.git.domain.model.GitBranch
import com.aharou.feature.git.domain.model.GitCommit
import com.aharou.feature.git.domain.model.GitFileChange
import com.aharou.feature.git.domain.model.GitGraph
import com.aharou.feature.git.domain.model.GitPendingOperation
import com.aharou.feature.git.domain.model.GitStash
import com.aharou.feature.git.domain.model.GitStatus
import com.aharou.feature.git.domain.model.GitTag
import com.aharou.feature.git.presentation.component.DiffData
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Git 页的 UI 状态与操作。
 *
 * 进入页面即 [refresh] 并发拉取 status/graph/remote，随后异步拉取全量分支/标签；每个写操作
 * （暂存/提交/拉取/推送）执行后自动刷新并通过 [GitUiState.toast] 反馈。[GitUiState.busy]
 * 守卫防止并发写操作相互踩踏。
 */
/** Git「温柔提示」类型：操作失败原因属于未配置署名 / 未配置凭据，引导去「凭据与署名」页填写。 */
enum class GitSetupGuide { IDENTITY, CREDENTIALS }

private fun GitGraph.toGitCommits() =
    commits.map { GitCommit(it.hash, it.shortHash, it.author, it.date, it.message) }

@HiltViewModel
class GitViewModel @Inject constructor(
    private val repository: GitRepository,
    @param:ApplicationContext private val context: Context,
    private val agentWorkflow: AgentWorkflow,
    private val workspaceRepository: WorkspaceRepository,
    private val preCommitController: PreCommitCheckController,
    private val cloneController: GitCloneController,
    private val diffCalculator: GitDiffCalculator,
) : ViewModel() {

    private companion object {
        const val TAG = "GitViewModel"
    }

    data class GitUiState(
        val loading: Boolean = true,
        val notARepo: Boolean = false,
        /** 容器未就绪提示；非 null 时页面展示专用空态与重试按钮，避免落入空白或误判非仓库。 */
        val notReadyHint: String? = null,
        val status: GitStatus? = null,
        val branches: List<GitBranch> = emptyList(),
        val commits: List<GitCommit> = emptyList(),
        /** 拓扑图视图：提交（含父哈希）+ 引用 + 泳道布局，供 LogTab 绘制彩色分支连线。 */
        val graph: GitGraph = GitGraph.EMPTY,
        val tags: List<GitTag> = emptyList(),
        val busy: Boolean = false,
        val toast: String? = null,
        /**
         * 结构化克隆进度（阶段、加权百分比、已接收字节与速率）。仅克隆写操作中非 null。
         */
        val cloneProgress: CloneProgress? = null,
        /** 当前选中的仓库是否为浅克隆（用于在提交图提示并展示「补全历史」按钮）。 */
        val isShallowRepo: Boolean = false,
        /** 正在执行 `git fetch --unshallow` 补全历史。 */
        val unshallowing: Boolean = false,
        /** 当前工作区是否位于外部手机存储（FUSE），用于在克隆对话框内提示可能偏慢。 */
        val isExternalWorkspace: Boolean = false,
        /** 是否已配置远程仓库，控制拉取/推送按钮可用性。 */
        val hasRemote: Boolean = false,
        /** 是否已配置全局署名 user.name（git config --global），控制提交按钮可用性；无署名提交会成为失败提交。 */
        val hasIdentity: Boolean = false,
        /** 工作区里发现的 git 仓库路径列表（工作区根 + 一层子目录）。 */
        val repos: List<String> = emptyList(),
        val target: GitOperationTarget? = null,
        /** 工作区根的一层直接子目录（仓库选择弹窗展示扫描范围）。 */
        val subdirs: List<String> = emptyList(),
        /** 是否显示仓库选择弹窗。 */
        val repoPickerVisible: Boolean = false,
        /** 当前在详情弹层中查看的提交 hash；null 表示未打开。 */
        val commitDetailHash: String? = null,
        /** 已懒加载的提交文件清单，按 hash 缓存。 */
        val commitFiles: Map<String, List<GitFileChange>> = emptyMap(),
        /** 正在加载文件清单的提交 hash。 */
        val loadingCommit: String? = null,
        /** 正在分页加载更旧的提交（滚动到底触发）。不置 busy，避免阻塞写操作。 */
        val graphLoadingMore: Boolean = false,
        /** 全量分支/标签是否已加载（进入页面即后台拉取，不阻塞首屏；切 BRANCHES tab 时未完成则继续等）。 */
        val branchesLoaded: Boolean = false,
        /** 正在加载全量分支/标签。 */
        val branchesLoading: Boolean = false,
        /** 储藏列表。 */
        val stashes: List<GitStash> = emptyList(),
        /** 正在加载储藏列表。 */
        val stashesLoading: Boolean = false,
        /** 正在切换分支。 */
        val checkoutLoading: String? = null,
        /** 已展开的未跟踪目录 → 其下未跟踪文件清单。git status 把新目录折叠成一行，展开时按需查询。 */
        val untrackedDirFiles: Map<String, List<String>> = emptyMap(),
        /** 正在展开的未跟踪目录路径。 */
        val untrackedDirLoading: String? = null,
        /** 正在生成提交信息。 */
        val generatingCommitMessage: Boolean = false,
        /** 是否显示 diff 全屏页；进入即置 true，diffData 为 null 时页内显示加载中。 */
        val diffVisible: Boolean = false,
        /** 正在查看 diff 的文件路径；加载中（diffData 为 null）时供顶栏显示文件名。 */
        val diffPath: String? = null,
        /** diff 视图数据；非 null 时 diff 页渲染内容。 */
        val diffData: DiffData? = null,
        /** 「温柔提示」引导类型；非 null 时 GitScreen 弹出引导弹窗（去「凭据与署名」填写）。 */
        val setupGuide: GitSetupGuide? = null
    ) {
        val currentRepo get() = target?.repoPath
        val workspaceRoot get() = target?.workspaceRoot.orEmpty()
    }

    private val _state = MutableStateFlow(GitUiState())
    val state: StateFlow<GitUiState> = _state.asStateFlow()
    private var refreshJob: Job? = null
    private var pushCheck: Job? = null

    internal fun isCurrent(target: GitOperationTarget?): Boolean =
        target != null && target.isCurrent(_state.value.target, repository.workspaceRoot())

    private fun GitOperationTarget.active() = this@GitViewModel.isCurrent(this)

    private fun launchRepo(block: suspend GitOperationTarget.() -> Unit) {
        val target = _state.value.target ?: return
        viewModelScope.launch(target) { if (isCurrent(target)) target.block() }
    }

    private fun GitOperationTarget.publish(change: (GitUiState) -> GitUiState) {
        _state.update { if (this.isCurrent(it.target, repository.workspaceRoot())) change(it) else it }
    }

    init {
        viewModelScope.launch {
            workspaceRepository.current.map { it?.path }.distinctUntilChanged().collect {
                if (_state.value.target == null) refresh() else onWorkspaceChanged()
            }
        }
    }

    private fun onWorkspaceChanged() {
        // 克隆到新建工作区过程中 switchToNewWorkspace 会触发工作区变更，此时由 cloneRepo 自己收尾刷新。
        if (_state.value.busy && _state.value.cloneProgress != null && _state.value.currentRepo == null) return
        if (_state.value.workspaceRoot == repository.workspaceRoot()) return
        refreshJob?.cancel()
        repository.setRepoPath(null)
        preCommitController.clear()
        _state.value = GitUiState(loading = true)
        refresh()
    }

    /** 仓库快照：并发拉取 status/graph/remote（+可选 identity）的结果。不含全量分支/标签——
     * 那些在 [refresh] 成功后异步拉取（[loadBranches]），避免阻塞首屏。
     * graph 的 refs 标注只用本地分支（[repository.localRefsOnly]，亚秒级），远程/标签标注由 [loadBranches] 补全。 */
    private data class RepoSnapshot(
        val status: GitStatus,
        val graph: GitGraph,
        val hasRemote: Boolean,
        val hasIdentity: Boolean = false,
        val isShallow: Boolean = false,
        val untrackedDirFiles: Map<String, List<String>> = emptyMap()
    )

    /** 并发拉取轻量快照：status + graph(本地 refs) + remote + 可选 identity/shallow。 */
    private suspend fun loadSnapshot(includeIdentity: Boolean): RepoSnapshot = coroutineScope {
        val s = async { repository.status() }
        val localRefs = async { repository.localRefsOnly() }
        val r = async { repository.hasRemote() }
        val id = async { if (includeIdentity) repository.getUserName().isNotBlank() else false }
        val shallow = async { repository.isShallowRepository() }
        val g = async { repository.graph(refs = localRefs.await()) }
        val status = s.await()
        RepoSnapshot(status, g.await(), r.await(), id.await(), shallow.await(), reloadExpandedUntrackedDirs(status))
    }

    /**
     * 刷新后重查已展开的未跟踪目录，保住展开态。只保留仍出现在 [GitStatus.untracked] 里的目录——
     * 目录被暂存或删除后就不该再留着陈旧的文件列表。
     */
    private suspend fun reloadExpandedUntrackedDirs(status: GitStatus): Map<String, List<String>> {
        val dirs = _state.value.untrackedDirFiles.keys.filter { it in status.untracked }
        if (dirs.isEmpty()) return emptyMap()
        return coroutineScope {
            dirs.map { dir -> dir to async { repository.untrackedFilesIn(dir) } }
                .associate { (dir, deferred) -> dir to deferred.await() }
        }
    }

    /**
     * 加载全量分支/标签（进入页面 [refresh] 成功后即触发，无需等切 BRANCHES tab）。
     * 一次 [repository.loadAllRefs] 拉取，填充 branches/tags 并用全量 refs 更新 graph 的标注。
     * 不置 busy，只读不阻塞写操作。已加载过则跳过；写操作后需手动调 [refreshBranchesIfLoaded] 同步。
     */
    fun loadBranches() {
        if (_state.value.branchesLoading || _state.value.branchesLoaded) return
        _state.update { it.copy(branchesLoading = true) }
        launchRepo {
            try {
                val allRefs = repository.loadAllRefs()
                if (!active()) return@launchRepo
                // 在最新 state.graph 上纯内存重贴全量 refs（不重跑 git log），消除与 loadMoreCommits 的覆盖竞态。
                publish {
                    val updatedGraph = repository.retagGraphRefs(it.graph, allRefs.refsByCommit)
                    it.copy(
                        branches = allRefs.branches,
                        tags = allRefs.tags,
                        graph = updatedGraph,
                        branchesLoading = false,
                        branchesLoaded = true
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载分支列表失败", e)
                publish { it.copy(branchesLoading = false, toast = context.getString(R.string.git_toast_load_branches_failed, e.message)) }
            }
        }
    }

    /**
     * 写操作后同步刷新已加载的分支/标签（若已加载过）。未加载过则不主动拉，保持延迟加载语义。
     */
    private fun refreshBranchesIfLoaded() {
        if (!_state.value.branchesLoaded) return
        launchRepo {
            try {
                val allRefs = repository.loadAllRefs()
                if (!active()) return@launchRepo
                publish { it.copy(branches = allRefs.branches, tags = allRefs.tags) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "刷新分支列表失败", e)
            }
        }
    }

    fun refresh() = refreshSelection(null)

    private fun refreshSelection(requested: String?) {
        if (_state.value.busy) return
        refreshJob?.cancel()
        pushCheck?.cancel()
        val root = repository.workspaceRoot()
        // 容器未就绪时不执行 git 命令，直接展示明确空态与重试入口，避免误显示"非 Git 仓库"。
        repository.notReadyHint()?.let { hint ->
            _state.update { it.copy(loading = false, notReadyHint = hint, toast = null) }
            return
        }
        _state.update { it.copy(loading = true, notReadyHint = null, toast = null, repoPickerVisible = false) }
        refreshJob = viewModelScope.launch {
            fun current() = isActive && root == repository.workspaceRoot()
            try {
                if (requested != null && !repository.isGitRepo(requested)) {
                    if (current()) _state.update { it.copy(loading = false, toast = context.getString(R.string.git_toast_not_repo)) }
                    return@launch
                }
                if (!current()) return@launch
                val repos = repository.discoverRepos()
                if (!current()) return@launch
                val subdirs = repository.listSubdirectories()
                if (!current()) return@launch
                if (requested != null && requested !in repos) {
                    _state.update { it.copy(loading = false, toast = context.getString(R.string.git_toast_not_repo)) }
                    return@launch
                }
                val previous = _state.value.currentRepo ?: repository.currentRepoPath
                val effectiveRepo = requested ?: previous?.takeIf { it in repos } ?: repos.firstOrNull()
                val target = selectTarget(root, effectiveRepo)
                _state.update { it.copy(repos = repos, subdirs = subdirs) }
                if (effectiveRepo == null) {
                    _state.update {
                        it.copy(
                            loading = false,
                            notARepo = true,
                            isShallowRepo = false,
                            isExternalWorkspace = cloneController.isCurrentWorkspaceExternal(),
                        )
                    }
                    return@launch
                }
                val snap = withContext(target) { loadSnapshot(includeIdentity = true) }
                if (!current() || !isCurrent(target)) return@launch
                val commits = snap.graph.toGitCommits()
                _state.update {
                    it.copy(
                        loading = false,
                        notARepo = false,
                        status = snap.status,
                        commits = commits,
                        graph = snap.graph,
                        hasRemote = snap.hasRemote,
                        hasIdentity = snap.hasIdentity,
                        isShallowRepo = snap.isShallow,
                        isExternalWorkspace = cloneController.isCurrentWorkspaceExternal(),
                        untrackedDirFiles = snap.untrackedDirFiles,
                        branchesLoaded = false,
                        branchesLoading = false,
                        branches = emptyList(),
                        tags = emptyList(),
                    )
                }
                // 页面已打开：后台拉取全量分支/标签，用户切到 BRANCHES tab 时无需再等。
                loadBranches()
                // 储藏列表不在 status 里，不随刷新拉一次的话首次打开储藏面板永远是空的。
                loadStashes()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!current()) return@launch
                FileLogger.e(TAG, "刷新失败", e)
                val error = if (requested == null) R.string.git_toast_refresh_failed else R.string.git_toast_switch_repo_failed
                _state.update { it.copy(loading = false, toast = context.getString(error, e.message.orEmpty())) }
            }
        }
    }

    private fun selectTarget(root: String, path: String?): GitOperationTarget {
        repository.setRepoPath(path)
        _state.value.target?.takeIf { it.workspaceRoot == root && it.repoPath == path }?.let { return it }
        preCommitController.clear()
        val target = GitOperationTarget(root, path)
        _state.value = GitUiState(target = target)
        return target
    }

    /** git 失败原文 → 友好文案；无匹配场景回退原文。文案资源在 presentation 层解析。 */
    private fun friendlyGitMessage(raw: String): String =
        GitErrorMessage.friendlyRes(raw)?.let(context::getString) ?: raw

    /** 执行一个写操作：置 busy → 跑命令 → 刷新 → 反馈。操作间互斥。 */
    private fun runAction(
        @StringRes nameRes: Int,
        action: suspend () -> String,
        onComplete: (suspend GitOperationTarget.() -> Unit)? = null
    ) {
        val state = _state.value
        if (state.busy || state.loading || !isCurrent(state.target)) return
        if ((state.currentRepo == null) != (nameRes == R.string.git_action_init)) return
        pushCheck?.cancel()
        _state.update { it.copy(busy = true, toast = null, cloneProgress = null) }
        launchRepo {
            val name = context.getString(nameRes)
            var guideKind: GitSetupGuide? = null
            val msg = try {
                action()
                context.getString(R.string.git_toast_action_success, name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "${name}失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                val raw = reason ?: ""
                // 未配置署名 / 凭据 时给「温柔提示」引导，而不是只 toast 一句失败原因。
                guideKind = when {
                    GitErrorMessage.isIdentityFailure(raw) -> GitSetupGuide.IDENTITY
                    GitErrorMessage.isAuthFailure(raw) -> GitSetupGuide.CREDENTIALS
                    else -> null
                }
                context.getString(R.string.git_toast_action_failed, name, friendlyGitMessage(raw))
            }
            if (!active()) return@launchRepo
            try {
                if (repository.isRepo()) {
                    if (!active()) return@launchRepo
                    val snap = loadSnapshot(includeIdentity = false)
                    if (!active()) return@launchRepo
                    val commits = snap.graph.toGitCommits()
                    publish {
                        it.copy(
                            busy = false,
                            cloneProgress = null,
                            status = snap.status,
                            commits = commits,
                            graph = snap.graph,
                            hasRemote = snap.hasRemote,
                            isShallowRepo = snap.isShallow,
                            untrackedDirFiles = snap.untrackedDirFiles,
                            notARepo = false,
                            toast = msg,
                            setupGuide = guideKind ?: it.setupGuide,
                        )
                    }
                    refreshBranchesIfLoaded()
                    if (active()) onComplete?.invoke(this)
                } else {
                    publish { it.copy(busy = false, cloneProgress = null, notARepo = true, toast = msg, setupGuide = guideKind ?: it.setupGuide) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                publish { it.copy(busy = false, cloneProgress = null, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    fun stage(path: String) = runAction(R.string.git_stage, { repository.stage(path) })
    fun unstage(path: String) = runAction(R.string.git_unstage, { repository.unstage(path) })
    fun stageAll() = runAction(R.string.git_action_stage_all, { repository.stageAll() })
    fun unstageAll() = runAction(R.string.git_action_unstage_all, { repository.unstageAll() })

    /**
     * 回退单个文件的改动。[staged] 为 true 时连已暂存内容一起还原到上次提交，否则只回退未暂存改动
     * （被删除的文件由此取回）。改动未提交过，回退后无法再找回，故 UI 侧须先二次确认。
     */
    fun revertFile(path: String, staged: Boolean) =
        runAction(R.string.git_action_revert, {
            if (staged) repository.revertToHead(path) else repository.revertWorktree(path)
        })

    /** 回退全部未暂存改动，已暂存内容保持不动。 */
    fun revertAllUnstaged() = runAction(R.string.git_action_revert_all, { repository.revertAllWorktree() })

    /** 删除未跟踪的文件或目录。这些文件从未提交过，删除后 git 无法恢复。 */
    fun deleteUntracked(path: String) =
        runAction(R.string.git_action_delete_file, { repository.deleteUntracked(path) })

    /**
     * 展开/收起一个折叠的未跟踪目录（`git status` 把新目录显示成 `dir/` 一行）。展开时按需查询目录下
     * 未跟踪文件，使其可单独查看差异或删除。不置 busy——只读查询不该阻塞写操作。
     */
    fun toggleUntrackedDir(dir: String) {
        if (dir in _state.value.untrackedDirFiles) {
            _state.update { it.copy(untrackedDirFiles = it.untrackedDirFiles - dir) }
            return
        }
        if (_state.value.untrackedDirLoading != null) return
        _state.update { it.copy(untrackedDirLoading = dir) }
        launchRepo {
            val files = try {
                repository.untrackedFilesIn(dir)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载未跟踪目录失败: $dir", e)
                emptyList()
            }
            publish {
                it.copy(untrackedDirFiles = it.untrackedDirFiles + (dir to files), untrackedDirLoading = null)
            }
        }
    }
    /** 提交弹窗的「跑门禁」状态与动作，实体在 [PreCommitCheckController]。 */
    val preCheck: StateFlow<PreCommitCheckController.State> = preCommitController.state

    fun runPreCommitChecks() {
        launchRepo { preCommitController.run() }
    }

    fun clearPreCheck() = preCommitController.clear()

    fun commit(message: String, amend: Boolean = false) =
        runAction(R.string.git_action_commit, { repository.commit(message, amend) })

    /**
     * 调用 AI 根据暂存差异生成提交信息。
     */
    fun generateCommitMessage(onResult: (String) -> Unit) {
        if (_state.value.generatingCommitMessage) return
        _state.update { it.copy(generatingCommitMessage = true) }
        launchRepo {
            try {
                val diff = repository.diffForCommitMessage()
                if (!active()) return@launchRepo
                if (diff.isBlank()) {
                    _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_no_diff_for_commit)) }
                    return@launchRepo
                }
                val message = agentWorkflow.generateCommitMessage(diff)
                if (!active()) return@launchRepo
                _state.update { it.copy(generatingCommitMessage = false) }
                if (!message.isNullOrBlank()) {
                    onResult(message)
                } else {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_generate_commit_failed)) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "生成提交信息异常", e)
                publish { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_generate_commit_failed)) }
            }
        }
    }
    /**
     * 初始化 / 克隆成功后重新发现仓库：这两步都让当前工作区根成为仓库，重扫一遍把仓库列表、
     * 子目录与当前仓库对齐（不走 [refresh]，免得把刚设好的成功提示 toast 清掉）。
     */
    private suspend fun GitOperationTarget.resyncRepoDiscovery() {
        if (!active()) return
        val repos = repository.discoverRepos()
        if (!active()) return
        val subdirs = repository.listSubdirectories()
        publish { it.copy(repos = repos, subdirs = subdirs) }
    }

    private fun bindRoot(root: String): GitOperationTarget {
        val target = GitOperationTarget(root, root)
        repository.setRepoPath(root)
        _state.update { it.copy(target = target, repos = listOf(root), subdirs = emptyList()) }
        return target
    }

    /** 在当前工作区执行 `git init` 初始化仓库；成功后 runAction 末尾自动刷新（notARepo 翻 false）。 */
    fun initRepo() = runAction(
        R.string.git_action_init,
        { repository.initRepo() },
        onComplete = { bindRoot(workspaceRoot).resyncRepoDiscovery() }
    )

    /** 显示仓库选择弹窗（列出工作区根与其一层子目录，仅 Git 仓库可点选）。 */
    fun showRepoPicker() = _state.update { it.copy(repoPickerVisible = true) }

    /** 关闭仓库选择弹窗。 */
    fun hideRepoPicker() = _state.update { it.copy(repoPickerVisible = false) }

    /**
     * 切换到指定路径的 git 仓库（从发现列表选择）。先校验目标目录处于 git 工作树内，
     * 通过后记为当前仓库并刷新；校验失败只 toast，不动当前状态。
     */
    fun switchRepo(path: String) {
        val state = _state.value
        if (!isCurrent(state.target) || path !in state.repos) return
        refreshSelection(path)
    }

    /**
     * 克隆仓库：
     * - 克隆期间实时更新结构化进度；
     * - 克隆成功后只拉轻量的 status + hasRemote + shallow 立即解除 busy 进入仓库页，
     *   提交图、分支与仓库发现异步补充，避免收尾并发 5 条 git 命令让页面多卡 10-30 秒；
     * - 克隆失败时自动清掉残留目录/断链，保证重试不会被卡死。
     */
    fun cloneRepo(workspaceName: String, url: String, fullHistory: Boolean = false) {
        val source = _state.value.target ?: return
        if (_state.value.busy || !isCurrent(source)) return
        _state.update { it.copy(busy = true, toast = null, cloneProgress = null) }
        viewModelScope.launch {
            val actionName = context.getString(R.string.git_action_clone)
            var guideKind: GitSetupGuide? = null
            var cloneSucceeded = false
            val msg = try {
                cloneController.executeClone(workspaceName, url, fullHistory) { progress ->
                    source.publish { s -> if (s.cloneProgress == progress) s else s.copy(cloneProgress = progress) }
                }
                cloneSucceeded = true
                context.getString(R.string.git_toast_action_success, actionName)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "${actionName}失败", e)
                val raw = (e as? GitCommandFailureException)?.output ?: e.message.orEmpty()
                if (GitErrorMessage.isAuthFailure(raw)) guideKind = GitSetupGuide.CREDENTIALS
                context.getString(R.string.git_toast_action_failed, actionName, friendlyGitMessage(raw))
            }

            if (_state.value.target !== source) return@launch
            if (!cloneSucceeded) {
                if (!isCurrent(source)) {
                    _state.update { it.copy(busy = false, cloneProgress = null) }
                    onWorkspaceChanged()
                    return@launch
                }
                val notARepo = withContext(source) { !repository.isRepo() }
                source.publish {
                    it.copy(
                        busy = false,
                        cloneProgress = null,
                        notARepo = notARepo,
                        toast = msg,
                        setupGuide = guideKind ?: it.setupGuide,
                    )
                }
                return@launch
            }

            // 克隆刚成功：先查 status + hasRemote + shallow 立即开放状态页，graph/分支异步补全。
            val target = bindRoot(repository.workspaceRoot())
            try {
                val (status, hasRemote, isShallow) = withContext(target) {
                    val s = async { repository.status() }
                    val r = async { repository.hasRemote() }
                    val sh = async { repository.isShallowRepository() }
                    Triple(s.await(), r.await(), sh.await())
                }
                if (!isCurrent(target)) return@launch
                target.publish {
                    it.copy(
                        busy = false,
                        cloneProgress = null,
                        status = status,
                        hasRemote = hasRemote,
                        isShallowRepo = isShallow,
                        isExternalWorkspace = cloneController.isCurrentWorkspaceExternal(),
                        commits = emptyList(),
                        graph = GitGraph.EMPTY,
                        branchesLoaded = false,
                        branchesLoading = false,
                        branches = emptyList(),
                        tags = emptyList(),
                        notARepo = false,
                        toast = msg,
                    )
                }
                // 异步补全提交图、仓库发现与分支，不再把 busy 挂在用户眼前。
                launchRepo {
                    runCatching {
                        resyncRepoDiscovery()
                        if (!active()) return@launchRepo
                        val localRefs = repository.localRefsOnly()
                        val graph = repository.graph(refs = localRefs)
                        if (!active()) return@launchRepo
                        publish { it.copy(graph = graph, commits = graph.toGitCommits()) }
                        loadBranches()
                    }.onFailure { FileLogger.w(TAG, "克隆后异步补全提交图失败", it) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                target.publish {
                    it.copy(
                        busy = false,
                        cloneProgress = null,
                        toast = context.getString(R.string.git_toast_action_refresh_failed, msg)
                    )
                }
            }
        }
    }

    /** 补全浅克隆仓库的完整历史（`git fetch --unshallow`）。 */
    fun unshallowRepo() {
        if (_state.value.busy || _state.value.unshallowing) return
        _state.update { it.copy(unshallowing = true, toast = null) }
        launchRepo {
            val actionName = context.getString(R.string.git_clone_unshallow)
            val msg = try {
                repository.unshallow()
                context.getString(R.string.git_toast_action_success, actionName)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "补全完整历史失败", e)
                val raw = (e as? GitCommandFailureException)?.output ?: e.message.orEmpty()
                context.getString(R.string.git_toast_action_failed, actionName, friendlyGitMessage(raw))
            }
            if (!active()) return@launchRepo
            runCatching {
                val snap = loadSnapshot(includeIdentity = false)
                if (!active()) return@launchRepo
                publish {
                    it.copy(
                        unshallowing = false,
                        isShallowRepo = snap.isShallow,
                        status = snap.status,
                        graph = snap.graph,
                        commits = snap.graph.toGitCommits(),
                        hasRemote = snap.hasRemote,
                        toast = msg,
                    )
                }
                refreshBranchesIfLoaded()
            }.onFailure {
                publish { it.copy(unshallowing = false, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    fun formatCloneProgress(progress: CloneProgress): String = cloneController.formatProgress(progress)
    fun pull() {
        if (!_state.value.hasRemote) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_pull)) }
            return
        }
        runAction(R.string.git_pull, { repository.pull() })
    }
    fun push(onPromptRenameMaster: () -> Unit = {}) {
        if (!_state.value.hasRemote) {
            _state.update { it.copy(toast = context.getString(R.string.git_toast_no_remote_push)) }
            return
        }
        val target = _state.value.target ?: return
        if (!isCurrent(target) || _state.value.busy || _state.value.loading) return
        pushCheck?.cancel()
        pushCheck = viewModelScope.launch(target) {
            val prompt = try {
                repository.isFirstPushOfMaster()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isActive) target.publish {
                    val reason = (e as? GitCommandFailureException)?.output ?: e.message.orEmpty()
                    it.copy(toast = context.getString(R.string.git_toast_action_failed, context.getString(R.string.git_push), friendlyGitMessage(reason)))
                }
                return@launch
            }
            if (!isActive || !isCurrent(target) || _state.value.loading) return@launch
            pushCheck = null
            if (prompt) onPromptRenameMaster() else pushDirectly()
        }
    }

    /** 用户在首次推送 master 时选择重命名为 main 并推送。 */
    fun pushRenameMasterToMain() =
        runAction(R.string.git_push, { repository.renameMasterToMainAndPush() })

    /** 用户在首次推送 master 时选择保留 master 直接推送。 */
    fun pushDirectly() =
        runAction(R.string.git_push, { repository.push() })

    /**
     * 打开某条提交的详情弹层。若文件清单尚未加载则懒加载（不置 [GitUiState.busy]，
     * 因为这是只读查看，不应阻塞 status/branches 的写操作）。
     */
    fun openCommitDetail(hash: String) {
        val current = _state.value
        if (current.commitDetailHash == hash) return
        _state.update { it.copy(commitDetailHash = hash) }
        if (hash in current.commitFiles) return
        _state.update { it.copy(loadingCommit = hash) }
        launchRepo {
            val files = try {
                repository.commitFiles(hash)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载提交文件失败: $hash", e)
                emptyList()
            }
            publish {
                it.copy(commitFiles = it.commitFiles + (hash to files), loadingCommit = null)
            }
        }
    }

    fun closeCommitDetail() = _state.update { it.copy(commitDetailHash = null) }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    /** 关闭「温柔提示」引导弹窗。 */
    fun dismissSetupGuide() = _state.update { it.copy(setupGuide = null) }

    /**
     * 分页加载更旧的提交。UI 滚到底时调用：取已加载提交作为锚点，[repository.graphAppend] 用
     * `--skip` 取下一页并整体重算泳道布局，返回完整图直接替换 state.graph。不置 busy，避免阻塞写操作。
     * 守卫：正在加载或无更多时直接返回。失败 toast 提示且保留 hasMore 允许重试。
     */
    fun loadMoreCommits() {
        val current = _state.value
        if (current.graphLoadingMore || !current.graph.hasMore) return
        _state.update { it.copy(graphLoadingMore = true) }
        launchRepo {
            try {
                val graph = repository.graphAppend(current.graph.commits, current.graph.refs)
                val commits = graph.toGitCommits()
                publish { it.copy(graph = graph, commits = commits, graphLoadingMore = false) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载更多提交失败", e)
                publish { it.copy(graphLoadingMore = false, toast = context.getString(R.string.git_toast_load_more_failed, e.message)) }
            }
        }
    }

    /**
     * 切换到指定分支或标签。成功后刷新全量状态。
     */
    fun checkoutBranch(ref: String, isRemote: Boolean = false) {
        if (_state.value.busy || _state.value.loading || _state.value.checkoutLoading != null) return
        pushCheck?.cancel()
        _state.update { it.copy(checkoutLoading = ref, toast = null) }
        launchRepo {
            val msg = try {
                repository.checkout(ref, isRemote)
                context.getString(R.string.git_toast_checkout_success, ref)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "切换分支失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                context.getString(R.string.git_toast_checkout_failed, friendlyGitMessage(reason ?: ""))
            }
            if (!active()) return@launchRepo
            try {
                if (repository.isRepo()) {
                    if (!active()) return@launchRepo
                    val snap = loadSnapshot(includeIdentity = false)
                    if (!active()) return@launchRepo
                    val commits = snap.graph.toGitCommits()
                    publish { it.copy(checkoutLoading = null, status = snap.status, commits = commits, graph = snap.graph, hasRemote = snap.hasRemote, notARepo = false, toast = msg) }
                    // 切换分支后分支列表可能变化，若已加载过则刷新。
                    refreshBranchesIfLoaded()
                } else {
                    publish { it.copy(checkoutLoading = null, notARepo = true, toast = msg) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                publish { it.copy(checkoutLoading = null, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换。复用 runAction：置 busy → 跑命令 → 刷新 → toast。
     */
    fun createBranch(name: String, startPoint: String?, checkout: Boolean) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_branch, { repository.createBranch(name, startPoint, checkout) })
    }

    /**
     * 安全删除本地分支（git branch -d）。未合并或为当前分支时 git 报错，经 runAction toast 透出。
     */
    fun deleteBranch(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_branch, { repository.deleteBranch(name) })
    }

    /**
     * 删除远程分支（git push --delete）。会改远端，失败经 runAction toast 透出。
     */
    fun deleteRemoteBranch(ref: String) {
        if (ref.isBlank()) return
        runAction(R.string.git_action_delete_remote_branch, { repository.deleteRemoteBranch(ref) })
    }

    /**
     * 重命名本地分支（git branch -m）。当前分支也可重命名。失败经 runAction toast 透出。
     */
    fun renameBranch(oldName: String, newName: String) {
        if (oldName.isBlank() || newName.isBlank()) return
        runAction(R.string.git_action_rename_branch, { repository.renameBranch(oldName, newName) })
    }

    /**
     * 创建轻量标签（git tag <name>），指向当前 HEAD 或指定提交。失败经 runAction toast 透出。
     */
    fun createTag(name: String, commitHash: String? = null) {
        if (name.isBlank()) return
        runAction(R.string.git_action_create_tag, { repository.createTag(name, commitHash) })
    }

    /**
     * 重置当前分支到指定提交。
     */
    fun resetToCommit(commitHash: String, mode: String = "mixed") {
        if (commitHash.isBlank()) return
        runAction(R.string.git_reset_to_commit, { repository.resetToCommit(commitHash, mode) })
    }

    /**
     * 添加规则到 .gitignore。
     */
    fun addToGitignore(pattern: String) {
        if (pattern.isBlank()) return
        runAction(R.string.git_add_to_gitignore, { repository.addToGitignore(pattern) })
    }

    /**
     * 删除本地标签（git tag -d）。失败经 runAction toast 透出。
     */
    fun deleteTag(name: String) {
        if (name.isBlank()) return
        runAction(R.string.git_action_delete_tag, { repository.deleteTag(name) })
    }

    /**
     * 合并分支到当前分支。
     */
    fun mergeBranch(branch: String, noFf: Boolean = false) {
        if (branch.isBlank()) return
        runAction(R.string.git_action_merge, { repository.mergeBranch(branch, noFf) })
    }

    /** 中止当前挂起的合并 / 变基 / 遴选操作。 */
    fun abortMerge() {
        val op = _state.value.status?.pendingOperation ?: GitPendingOperation.NONE
        val actionRes = when (op) {
            GitPendingOperation.REBASE -> R.string.git_action_abort_rebase
            GitPendingOperation.CHERRY_PICK -> R.string.git_action_abort_cherry_pick
            GitPendingOperation.MERGE, GitPendingOperation.NONE -> R.string.git_action_abort_merge
        }
        runAction(actionRes, { repository.abortPendingOperation(op) })
    }

    /**
     * 冲突文件采用我方 / 对方版本：用对应版本覆盖工作区内容并暂存（冲突随之标记为已解决）。
     * 工作区那侧的内容会被覆盖且无法找回，故 UI 侧须先二次确认。
     */
    fun useOurs(path: String) =
        runAction(R.string.git_action_use_ours, { repository.resolveConflictWithOurs(path) })

    fun useTheirs(path: String) =
        runAction(R.string.git_action_use_theirs, { repository.resolveConflictWithTheirs(path) })

    /**
     * 加载储藏列表。
     */
    fun loadStashes() {
        launchRepo {
            publish { it.copy(stashesLoading = true) }
            val list = runCatching { repository.stashList() }.getOrDefault(emptyList())
            publish { it.copy(stashes = list, stashesLoading = false) }
        }
    }

    /**
     * 储藏工作区改动。
     */
    fun stashSave(message: String? = null, includeUntracked: Boolean = false) {
        runAction(R.string.git_action_stash, { repository.stashSave(message, includeUntracked) }) {
            loadStashes()
        }
    }

    /**
     * 弹出指定储藏（应用并删除）。
     */
    fun stashPop(index: String = "stash@{0}") {
        runAction(R.string.git_stash_pop, { repository.stashPop(index) }) {
            loadStashes()
        }
    }

    /**
     * 应用指定储藏（保留记录）。
     */
    fun stashApply(index: String = "stash@{0}") {
        runAction(R.string.git_stash_apply, { repository.stashApply(index) }) {
            loadStashes()
        }
    }

    /**
     * 丢弃指定储藏。
     */
    fun stashDrop(index: String) {
        runAction(R.string.git_stash_drop, { repository.stashDrop(index) }) {
            loadStashes()
        }
    }

    /**
     * 清空全部储藏记录。
     */
    fun stashClear() {
        runAction(R.string.git_stash_clear, { repository.stashClear() }) {
            loadStashes()
        }
    }

    /** 退出 diff 视图，清空 diff 状态。 */
    fun clearDiff() = _state.update { it.copy(diffVisible = false, diffPath = null, diffData = null) }

    fun loadCommitFileDiff(hash: String, path: String) =
        launchDiff(path) { diffCalculator.commitFileDiff(repository, hash, path) }

    fun loadWorktreeDiff(path: String) =
        launchDiff(path) { diffCalculator.worktreeDiff(repository, path) }

    fun loadStagedDiff(path: String) =
        launchDiff(path) { diffCalculator.stagedDiff(repository, path) }

    fun loadUntrackedDiff(path: String) =
        launchDiff(path) { diffCalculator.untrackedDiff(repository, path) }

    private fun launchDiff(path: String, loader: suspend () -> DiffData) {
        if (_state.value.diffVisible) return
        _state.update { it.copy(diffVisible = true, diffPath = path, diffData = null) }
        launchRepo {
            val data = runCatching { loader() }.getOrElse { e ->
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载 diff 失败: $path", e)
                null
            }
            if (!active() || _state.value.diffPath != path) return@launchRepo
            if (data == null) {
                publish { it.copy(diffVisible = false, diffData = null, toast = context.getString(R.string.git_toast_diff_failed)) }
            } else {
                publish { it.copy(diffData = data) }
            }
        }
    }
}
