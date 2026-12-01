package com.aharou.feature.git.presentation

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import com.aharou.feature.git.domain.CloneProgress
import com.aharou.feature.git.domain.GitCommandFailureException
import com.aharou.feature.git.domain.GitErrorMessage
import com.aharou.feature.git.domain.GitRepository
import com.aharou.feature.git.domain.model.GitBranch
import com.aharou.feature.git.domain.model.GitCommit
import com.aharou.feature.git.domain.model.GitFileChange
import com.aharou.feature.git.domain.model.GitGraph
import com.aharou.feature.git.domain.model.GitStash
import com.aharou.feature.git.domain.model.GitStatus
import com.aharou.feature.git.domain.model.GitTag
import com.aharou.feature.git.presentation.component.DiffData
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
        /** diff 两侧内容的来源标记，只进 [DiffData.oldRef]/[DiffData.newRef] 供排查，不展示给用户。 */
        const val REF_WORKTREE = "worktree"
        const val REF_INDEX = "index"
        const val REF_EMPTY = "empty"
    }

    data class GitUiState(
        val loading: Boolean = true,
        val notARepo: Boolean = false,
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
        /** 当前选中的 git 仓库路径；null 表示未选中（工作区根与子目录都不是仓库）。 */
        val currentRepo: String? = null,
        /** 工作区根的一层直接子目录（仓库选择弹窗展示扫描范围）。 */
        val subdirs: List<String> = emptyList(),
        /** 当前工作区根路径（仓库选择弹窗的基准目录）。 */
        val workspaceRoot: String = "",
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
    )

    private val _state = MutableStateFlow(GitUiState())
    val state: StateFlow<GitUiState> = _state.asStateFlow()

    init { refresh() }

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
        viewModelScope.launch {
            try {
                val allRefs = repository.loadAllRefs()
                // 用全量 refs 更新 graph 标注（远程分支+标签补全）。
                val graph = repository.graphAppend(_state.value.graph.commits, allRefs.refsByCommit)
                val commits = graph.toGitCommits()
                _state.update {
                    it.copy(branches = allRefs.branches, tags = allRefs.tags, graph = graph, commits = commits, branchesLoading = false, branchesLoaded = true)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载分支列表失败", e)
                _state.update { it.copy(branchesLoading = false, toast = context.getString(R.string.git_toast_load_branches_failed, e.message)) }
            }
        }
    }

    /**
     * 写操作后同步刷新已加载的分支/标签（若已加载过）。未加载过则不主动拉，保持延迟加载语义。
     */
    private fun refreshBranchesIfLoaded() {
        if (!_state.value.branchesLoaded) return
        viewModelScope.launch {
            try {
                val allRefs = repository.loadAllRefs()
                _state.update { it.copy(branches = allRefs.branches, tags = allRefs.tags) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "刷新分支列表失败", e)
            }
        }
    }

    fun refresh() {
        if (_state.value.busy) return
        // 容器未就绪时不执行 git 命令，直接提示用户去终端页完成初始化，避免误显示"非 Git 仓库"。
        repository.notReadyHint()?.let { hint ->
            _state.update { it.copy(loading = false, toast = hint) }
            return
        }
        _state.update { it.copy(loading = true, toast = null) }
        viewModelScope.launch {
            try {
                // 先发现工作区里的仓库（根 + 一层子目录），选中当前或默认仓库——后续所有 git 命令
                // 都在选中仓库里跑（工作区根不是仓库、而某个子目录才是时也能用）。
                val repos = repository.discoverRepos()
                val subdirs = repository.listSubdirectories()
                val root = repository.workspaceRoot()
                val previous = repository.currentRepoPath
                // 已选仓库不在了（切了工作区 / 目录被删）就回退：根仓库优先，否则第一个子目录仓库。
                val effectiveRepo = previous?.takeIf { it in repos } ?: repos.firstOrNull()
                if (effectiveRepo != previous) clearRepoScopedState()
                repository.setRepoPath(effectiveRepo)
                if (effectiveRepo == null) {
                    _state.update {
                        it.copy(
                            loading = false,
                            notARepo = true,
                            repos = repos,
                            subdirs = subdirs,
                            workspaceRoot = root,
                            currentRepo = null,
                            isShallowRepo = false,
                            isExternalWorkspace = cloneController.isCurrentWorkspaceExternal(),
                        )
                    }
                    return@launch
                }
                val snap = loadSnapshot(includeIdentity = true)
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
                        repos = repos,
                        subdirs = subdirs,
                        workspaceRoot = root,
                        currentRepo = effectiveRepo,
                    )
                }
                // 页面已打开：后台拉取全量分支/标签，用户切到 BRANCHES tab 时无需再等。
                loadBranches()
                // 储藏列表不在 status 里，不随刷新拉一次的话首次打开储藏面板永远是空的。
                loadStashes()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "刷新失败", e)
                _state.update { it.copy(loading = false, toast = context.getString(R.string.git_toast_refresh_failed, e.message)) }
            }
        }
    }

    /**
     * 清掉与「哪个仓库」强相关的缓存（提交详情、已展开的未跟踪目录、储藏列表）。切仓库后这些
     * 数据都属于旧仓库，留着会跟新仓库的内容混在一起。
     */
    private fun clearRepoScopedState() {
        _state.update {
            it.copy(
                commitDetailHash = null,
                commitFiles = emptyMap(),
                stashes = emptyList(),
                untrackedDirFiles = emptyMap()
            )
        }
    }

    /** git 失败原文 → 友好文案；无匹配场景回退原文。文案资源在 presentation 层解析。 */
    private fun friendlyGitMessage(raw: String): String =
        GitErrorMessage.friendlyRes(raw)?.let(context::getString) ?: raw

    /** 执行一个写操作：置 busy → 跑命令 → 刷新 → 反馈。操作间互斥。 */
    private fun runAction(
        @StringRes nameRes: Int,
        action: suspend () -> String,
        onComplete: (suspend () -> Unit)? = null
    ) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, toast = null, cloneProgress = null) }
        viewModelScope.launch {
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
            // 刷新以反映新状态；失败也刷新，让 UI 与仓库一致。
            try {
                if (repository.isRepo()) {
                    val snap = loadSnapshot(includeIdentity = false)
                    val commits = snap.graph.toGitCommits()
                    _state.update {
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
                    onComplete?.invoke()
                } else {
                    _state.update { it.copy(busy = false, cloneProgress = null, notARepo = true, toast = msg, setupGuide = guideKind ?: it.setupGuide) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(busy = false, cloneProgress = null, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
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
        viewModelScope.launch {
            val files = try {
                repository.untrackedFilesIn(dir)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载未跟踪目录失败: $dir", e)
                emptyList()
            }
            _state.update {
                it.copy(untrackedDirFiles = it.untrackedDirFiles + (dir to files), untrackedDirLoading = null)
            }
        }
    }
    /** 提交弹窗的「跑门禁」状态与动作，实体在 [PreCommitCheckController]。 */
    val preCheck: StateFlow<PreCommitCheckController.State> = preCommitController.state

    fun runPreCommitChecks() {
        viewModelScope.launch { preCommitController.run() }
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
        viewModelScope.launch {
            try {
                val diff = repository.diffForCommitMessage()
                if (diff.isBlank()) {
                    _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_no_diff_for_commit)) }
                    return@launch
                }
                val message = agentWorkflow.generateCommitMessage(diff)
                _state.update { it.copy(generatingCommitMessage = false) }
                if (!message.isNullOrBlank()) {
                    onResult(message)
                } else {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_generate_commit_failed)) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "生成提交信息异常", e)
                _state.update { it.copy(generatingCommitMessage = false, toast = context.getString(R.string.git_toast_generate_commit_failed)) }
            }
        }
    }
    /**
     * 初始化 / 克隆成功后重新发现仓库：这两步都让当前工作区根成为仓库，重扫一遍把仓库列表、
     * 子目录与当前仓库对齐（不走 [refresh]，免得把刚设好的成功提示 toast 清掉）。
     */
    private suspend fun resyncRepoDiscovery() {
        val repos = repository.discoverRepos()
        val root = repository.workspaceRoot()
        val subdirs = repository.listSubdirectories()
        val current = root.takeIf { it in repos } ?: repos.firstOrNull()
        if (current != repository.currentRepoPath) clearRepoScopedState()
        repository.setRepoPath(current)
        _state.update {
            it.copy(repos = repos, currentRepo = current, subdirs = subdirs, workspaceRoot = root)
        }
    }

    /** 在当前工作区执行 `git init` 初始化仓库；成功后 runAction 末尾自动刷新（notARepo 翻 false）。 */
    fun initRepo() = runAction(
        R.string.git_action_init,
        { repository.initRepo() },
        onComplete = { resyncRepoDiscovery() }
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
        if (_state.value.busy) return
        _state.update { it.copy(repoPickerVisible = false) }
        viewModelScope.launch {
            try {
                if (!repository.isGitRepo(path)) {
                    _state.update { it.copy(toast = context.getString(R.string.git_toast_not_repo)) }
                    return@launch
                }
                if (repository.currentRepoPath != path) clearRepoScopedState()
                repository.setRepoPath(path)
                refresh()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "切换仓库失败", e)
                _state.update { it.copy(toast = context.getString(R.string.git_toast_switch_repo_failed, e.message ?: "")) }
            }
        }
    }

    /**
     * 克隆仓库。
     *
     * 当前工作区还是空的（刚建好、还没放过东西）就直接克隆进去：不新建工作区、不去重名字，
     * 也不切走——人本来就在那儿，空目录里也没什么可保的。否则克隆到新建的独立工作区
     * （撞名时自动加后缀）。
     *
     * 工作区与会话一一对应（一会话一仓库一工作区），所以新工作区会顺带建一个会话，克隆成功
     * 后切过去。切工作区会停掉当前工作区的 AI 会话并关掉终端标签，所以这一步必须放在克隆
     * 成功之后——失败时当前会话与挂载点均不受影响。
     * 目标目录同时作为本次命令的挂载点，于是 `git clone <url> .` 落进目标目录而非别处。
     */
    /**
     * 克隆仓库：
     * - 克隆期间实时更新结构化进度；
     * - 克隆成功后只拉轻量的 status + hasRemote + shallow 立即解除 busy 进入仓库页，
     *   提交图、分支与仓库发现异步补充，避免收尾并发 5 条 git 命令让页面多卡 10-30 秒；
     * - 克隆失败时自动清掉残留目录/断链，保证重试不会被卡死。
     */
    fun cloneRepo(workspaceName: String, url: String, fullHistory: Boolean = false) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, toast = null, cloneProgress = null) }
        viewModelScope.launch {
            val actionName = context.getString(R.string.git_action_clone)
            var guideKind: GitSetupGuide? = null
            var cloneSucceeded = false
            val msg = try {
                cloneController.executeClone(workspaceName, url, fullHistory) { progress ->
                    _state.update { s -> if (s.cloneProgress == progress) s else s.copy(cloneProgress = progress) }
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

            if (!cloneSucceeded) {
                _state.update {
                    it.copy(
                        busy = false,
                        cloneProgress = null,
                        notARepo = !repository.isRepo(),
                        toast = msg,
                        setupGuide = guideKind ?: it.setupGuide,
                    )
                }
                return@launch
            }

            // 克隆刚成功：先查 status + hasRemote + shallow 立即开放状态页，graph/分支异步补全。
            try {
                val (status, hasRemote, isShallow) = coroutineScope {
                    val s = async { repository.status() }
                    val r = async { repository.hasRemote() }
                    val sh = async { repository.isShallowRepository() }
                    Triple(s.await(), r.await(), sh.await())
                }
                _state.update {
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
                launch {
                    runCatching {
                        resyncRepoDiscovery()
                        val localRefs = repository.localRefsOnly()
                        val graph = repository.graph(refs = localRefs)
                        _state.update { it.copy(graph = graph, commits = graph.toGitCommits()) }
                        loadBranches()
                    }.onFailure { FileLogger.w(TAG, "克隆后异步补全提交图失败", it) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update {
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
        viewModelScope.launch {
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
            runCatching {
                val snap = loadSnapshot(includeIdentity = false)
                _state.update {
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
                _state.update { it.copy(unshallowing = false, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
            }
        }
    }

    fun formatCloneProgress(progress: CloneProgress): String {
        val phaseLabel = context.getString(cloneController.phaseLabelRes(progress.phase))
        val pct = progress.percent
        if (pct == null) return phaseLabel
        if (pct >= 100) return context.getString(R.string.git_clone_finalizing)
        val parts = mutableListOf("$phaseLabel $pct%")
        progress.receivedBytes?.let { parts += cloneController.formatByteSize(it) }
        progress.speedBytesPerSec?.let { parts += "${cloneController.formatByteSize(it)}/s" }
        return parts.joinToString(" · ")
    }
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
        viewModelScope.launch {
            if (repository.isFirstPushOfMaster()) {
                onPromptRenameMaster()
            } else {
                runAction(R.string.git_push, { repository.push() })
            }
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
        viewModelScope.launch {
            val files = try {
                repository.commitFiles(hash)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载提交文件失败: $hash", e)
                emptyList()
            }
            _state.update {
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
        viewModelScope.launch {
            try {
                val graph = repository.graphAppend(current.graph.commits, current.graph.refs)
                val commits = graph.toGitCommits()
                _state.update { it.copy(graph = graph, commits = commits, graphLoadingMore = false) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "加载更多提交失败", e)
                _state.update { it.copy(graphLoadingMore = false, toast = context.getString(R.string.git_toast_load_more_failed, e.message)) }
            }
        }
    }

    /**
     * 切换到指定分支或标签。成功后刷新全量状态。
     */
    fun checkoutBranch(ref: String, isRemote: Boolean = false) {
        if (_state.value.busy || _state.value.checkoutLoading != null) return
        _state.update { it.copy(checkoutLoading = ref, toast = null) }
        viewModelScope.launch {
            val msg = try {
                repository.checkout(ref, isRemote)
                context.getString(R.string.git_toast_checkout_success, ref)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                FileLogger.e(TAG, "切换分支失败", e)
                val reason = (e as? GitCommandFailureException)?.output ?: e.message
                context.getString(R.string.git_toast_checkout_failed, friendlyGitMessage(reason ?: ""))
            }
            try {
                if (repository.isRepo()) {
                    val snap = loadSnapshot(includeIdentity = false)
                    val commits = snap.graph.toGitCommits()
                    _state.update { it.copy(checkoutLoading = null, status = snap.status, commits = commits, graph = snap.graph, hasRemote = snap.hasRemote, notARepo = false, toast = msg) }
                    // 切换分支后分支列表可能变化，若已加载过则刷新。
                    refreshBranchesIfLoaded()
                } else {
                    _state.update { it.copy(checkoutLoading = null, notARepo = true, toast = msg) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(checkoutLoading = null, toast = context.getString(R.string.git_toast_action_refresh_failed, msg)) }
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

    /**
     * 中止当前进行中的合并。
     */
    fun abortMerge() {
        runAction(R.string.git_action_abort_merge, { repository.abortMerge() })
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
        viewModelScope.launch {
            _state.update { it.copy(stashesLoading = true) }
            val list = runCatching { repository.stashList() }.getOrDefault(emptyList())
            _state.update { it.copy(stashes = list, stashesLoading = false) }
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

    /**
     * 退出 diff 视图，清空 diff 状态。
     */
    fun clearDiff() = _state.update { it.copy(diffVisible = false, diffPath = null, diffData = null) }

    /**
     * 加载某次提交中某文件的差异（改动前 vs 改动后）。
 * hash 为提交 hash，path 为文件路径。后台线程算 diff + 高亮，完成后填 diffData。
 */
    fun loadCommitFileDiff(hash: String, path: String) {
        openDiff(path)
        viewModelScope.launch {
            val data = runCatching { diffCalculator.computeDiff(path, "${hash}^", hash, repository::showFileContent) }
                .getOrElse { e ->
                    FileLogger.e(TAG, "加载提交文件 diff 失败: $path", e)
                    null
                }
            finishDiff(data)
        }
    }

    /**
     * 加载工作区某文件的未暂存差异（HEAD vs 工作区当前内容）。
 * path 为文件路径。用 showFileContent("HEAD", path) 取版本库快照，用 worktreeFileContent(path) 取工作区当前内容。
 */
    fun loadWorktreeDiff(path: String) {
        loadDiff(path, "HEAD", REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /** 加载某文件的暂存区差异（HEAD vs index）。 */
    fun loadStagedDiff(path: String) {
        loadDiff(path, "HEAD", REF_INDEX) { ref, p ->
            if (ref == REF_INDEX) repository.indexFileContent(p)
            else repository.showFileContent(ref, p)
        }
    }

    /**
     * 加载未跟踪文件的差异：版本库里没有任何版本，旧侧恒为空，整个文件按全新增呈现。
     */
    fun loadUntrackedDiff(path: String) {
        loadDiff(path, REF_EMPTY, REF_WORKTREE) { ref, p ->
            if (ref == REF_WORKTREE) repository.worktreeFileContent(p) else ""
        }
    }

    private fun loadDiff(
        path: String,
        oldRef: String,
        newRef: String,
        contentProvider: suspend (String, String) -> String
    ) {
        openDiff(path)
        viewModelScope.launch {
            val data = runCatching {
                diffCalculator.computeDiff(path, oldRef, newRef, contentProvider)
            }.getOrElse { e ->
                FileLogger.e(TAG, "加载 diff 失败: $path", e)
                null
            }
            finishDiff(data)
        }
    }

    /** 进入 diff 全屏页（页内加载中），已有 diff 页打开时忽略。 */
    private fun openDiff(path: String) {
        if (_state.value.diffVisible) return
        _state.update { it.copy(diffVisible = true, diffPath = path, diffData = null) }
    }

    /** diff 计算完成：成功填数据，失败关闭 diff 页并 toast。 */
    private fun finishDiff(data: DiffData?) {
        if (data == null) {
            _state.update { it.copy(diffVisible = false, diffData = null, toast = context.getString(R.string.git_toast_diff_failed)) }
        } else {
            _state.update { it.copy(diffData = data) }
        }
    }
}
