package com.aharou.feature.git.domain

import com.aharou.core.net.AppProxy
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandEvent
import com.aharou.feature.git.domain.model.GitBranch
import com.aharou.feature.git.domain.model.GitCommit
import com.aharou.feature.git.domain.model.GitFileChange
import com.aharou.feature.git.domain.model.GitGraph
import com.aharou.feature.git.domain.model.GitGraphRef
import com.aharou.feature.git.domain.model.GitPendingOperation
import com.aharou.feature.git.domain.model.GraphCommit
import com.aharou.feature.git.domain.model.GitStash
import com.aharou.feature.git.domain.model.GitStatus
import com.aharou.feature.git.domain.model.GitTag
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GitRepository"

/**
 * 在容器内执行 git 命令并解析输出。
 *
 * 直接复用 [LinuxContainerEngine.runCommandSync]（cwd = 当前工作区，绑定挂载到 ~/workspace），
 * 不经 agent 工具链 / 权限引擎——Git 页是用户主动操作。所有输出解析为纯领域模型。
 *
 * 命令经 [shellQuote] 逐参数转义后拼成单条 `git ...` 字符串交给 `/bin/sh -c`，故格式串里的
 * `|`、`%(...)`、含空格的路径都能安全传递。
 *
 * 所有命令带 `-c core.quotepath=false`：git 默认把路径里的非 ASCII 字节转成八进制转义
 * （`中文` → `\344\270\255\346\226\207`），关掉后直接输出 UTF-8 原文，中文目录/文件名不再乱码。
 */
@Singleton
class GitRepository @Inject constructor(
    private val engine: CommandEngine,
    private val workspaceRepository: WorkspaceRepository,
    private val preCommitChecker: PreCommitChecker,
) {
    /** 当前选中的 git 仓库路径；null 表示未指定（用工作区根）。由 [setRepoPath] 写入、[repoCwd] 读取。 */
    @Volatile
    var currentRepoPath: String? = null
        private set

    private companion object {
        /** 提交拓扑图每页加载条数。首批与每次「加载更多」都取这么多条，超过的需滚到底再拉。 */
        const val GRAPH_PAGE_SIZE = 100

        /** diff 允许读取的单侧文件字节上限：超过则不拉内容，直接降级为「文件过大」。 */
        const val MAX_DIFF_FILE_BYTES = 2L * 1024 * 1024

        /** 克隆流式无输出判定卡死的空闲阈值（毫秒）。 */
        const val CLONE_IDLE_TIMEOUT_MS = 120_000L
    }
    /**
     * 执行一条 `git` 子命令，返回合并后的 stdout+stderr 文本。仅用于只读命令（status/branches/log/remote 等）：
     * 这些靠输出解析、容错，git 非零退出码不会让 UI 误判（解析得空罢了）。凭据由 `credential.helper=store`
     * 经凭据文件自动注入（见 [com.aharou.feature.credentials.data.repository.FileCredentialRepository]），
     * 不在此按命令塞 `http.extraHeader`。
     * 每条参数经 [shellQuote] 单引号转义，含空格/特殊字符的值（提交消息、含空格路径等）安全传递。
     */
    private suspend fun git(
        vararg args: String
    ): String = gitRaw(args)

    /**
     * 当前 git 命令的执行目录：选中了子目录仓库用其路径，否则工作区根。
     * 所有真正执行 git（含读工作区文件）的位置都走它——切到子目录仓库后 status/log/stage 等
     * 必须落在那个仓库里，而不是工作区根。
     *
     * 选中路径不在当前工作区下（用户切了工作区、本类又是单例，旧选择会残留）时不认它，
     * 回到工作区根，避免命令被发到另一个工作区的仓库里。
     */
    private suspend fun repoCwd(): String {
        coroutineContext.ensureActive()
        val root = workspaceRepository.currentPath()
        // 页面操作绑定原仓；只有未绑定目标的其他调用方沿用默认选仓逻辑。
        coroutineContext[GitOperationTarget]?.let { return it.directory(root) }
        val selected = currentRepoPath ?: return root
        val rootPrefix = root.trimEnd('/')
        return if (selected == rootPrefix || selected.startsWith("$rootPrefix/")) selected else root
    }

    /** 设置当前选中的 git 仓库路径（null 回到工作区根）。 */
    fun setRepoPath(path: String?) {
        currentRepoPath = path
    }

    /** 当前工作区根路径（git 命令的默认执行目录，也是仓库扫描的基准目录）。 */
    fun workspaceRoot(): String = workspaceRepository.currentPath()

    /**
     * 扫描工作区根的一层直接子目录，返回「绝对路径 → 自身是否仓库根」。
     * 实现在 [GitRepoDiscovery]：远程模式下不能用本地 File 列目录，得走 engine 在容器/远端里扫。
     */
    private suspend fun scanDirectSubdirs(root: String = workspaceRoot()): List<Pair<String, Boolean>> =
        GitRepoDiscovery.scan(engine, root)

    /**
     * 发现工作区里的 git 仓库：工作区根 + 一层直接子目录，根优先、子目录按名称排序。
     * 工作区根沿用 [isGitRepo]（处于某仓库工作树内即算仓库，与改动前的 [isRepo] 一致），
     * 子目录只认自身是仓库根（见 [scanDirectSubdirs]）。
     */
    suspend fun discoverRepos(): List<String> {
        val root = workspaceRepository.currentPath()
        val repos = mutableListOf<String>()
        if (isGitRepo(root)) repos.add(root)
        repos += scanDirectSubdirs(root).filter { (_, isRepo) -> isRepo }.map { (path, _) -> path }
        return repos
    }

    /** 指定路径是否处于 git 工作树内（供切换仓库前校验）。异常（SSH 未连接、目录不存在等）返回 false。 */
    suspend fun isGitRepo(path: String): Boolean = runCatching {
        engine.runCommandSyncUnbounded("git rev-parse --is-inside-work-tree", path).output.trim() == "true"
    }.getOrElse { false }

    /** 列出工作区根的一层直接子目录（仓库选择弹窗展示扫描范围）。 */
    suspend fun listSubdirectories(): List<String> = scanDirectSubdirs().map { (path, _) -> path }

    /**
     * 执行一条 `git` **写**子命令，据退出码判成败：非零（真实失败）抛 [GitCommandFailureException]
     * 携带 git 输出文本，上层 [com.aharou.feature.git.presentation.GitViewModel.runAction] 据此如实显示
     * 「失败 + 原因」而非误报成功。代表场景：未配置署名提交、未授权推送、合并冲突。空退出码（超时/异常）
     * 同样按失败抛，避免静默成功。
     */
    private suspend fun gitChecked(
        vararg args: String
    ): String = gitCheckedWithTimeout(CommandEngine.DEFAULT_TIMEOUT_MS, *args)

    private suspend fun gitCheckedWithTimeout(
        timeoutMs: Long,
        vararg args: String
    ): String {
        // 用不限幅执行：diff 内容/文件内容可能远超 AI 工具链路的 4 万字符限幅，
        // 截断占位符会混入 diff 数据流被 UI 渲染成伪 diff 行。
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args), repoCwd(), timeoutMs)
        if (result.outputTruncated) throw GitOutputTooLargeException()
        if (result.exitCode == 0) return result.output
        throw GitCommandFailureException(result.output.ifBlank { "git 退出码 ${result.exitCode}" })
    }

    /** 拼命令并跑（不判退出码），[git] 与 [gitChecked] 复用。 */
    private suspend fun gitRaw(args: Array<out String>): String {
        val result = engine.runCommandSyncUnbounded(buildGitCommand(args), repoCwd())
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return result.output
    }

    /** 纯内存重贴 [graph] 的分支/标签标注，避免重跑 `git log` 与分页竞态。 */
    fun retagGraphRefs(graph: GitGraph, refs: Map<String, List<GitGraphRef>>): GitGraph =
        GitGraphBuilder.withRefs(graph, refs)

    /** 拼成交给 `/bin/sh -c` 的单条命令字符串，逐参数 [shellQuote] 转义。 */
    private fun buildGitCommand(args: Array<out String>): String = buildString {
        append("git -c core.quotepath=false")
        args.forEach { append(' '); append(shellQuote(it)) }
    }

    /** 当前选中的仓库（未选中时是工作区根）是否处于一个 git 工作树内。SSH 未连接等异常时返回 false 而非抛出，避免 UI 崩溃。 */
    suspend fun isRepo(): Boolean {
        return runCatching { git("rev-parse", "--is-inside-work-tree").trim() == "true" }
            .getOrElse { false }
    }

    /** 容器是否就绪可执行 git 命令；未就绪时返回引导文案（供 Git 页在刷新前提示用户去终端页初始化）。 */
    fun notReadyHint(): String? = engine.notReadyHint()

    /**
     * 在当前工作区初始化 git 仓库。
     *
     * 默认分支优先使用现代标准的 `main`（Git 2.28+ 支持 `git init -b main`），
     * 若环境 Git 版本较低不支持 `-b` 参数，降级为先 `git init` 再将未初始化的 HEAD 指向 `refs/heads/main`。
     */
    suspend fun initRepo(): String {
        return runCatching { gitChecked("init", "-b", "main") }
            .getOrElse {
                val out = gitChecked("init")
                runCatching { git("symbolic-ref", "HEAD", "refs/heads/main") }
                out
            }
    }

    /**
     * 克隆远程仓库到当前工作区根目录（`git clone <url> .`）。据退出码判成败，失败抛 [GitCommandFailureException]。
     *
     * 走流式通道而非 [gitCheckedWithTimeout]：克隆动辄几分钟，[CommandEngine.runCommandStream]
     * 能逐行拿到 `--progress` 写往 stderr 的阶段百分比，[onProgress] 据此驱动进度条。
     *
     * @param targetPath 克隆目标目录，同时也是本次命令的挂载点。默认当前工作区。
     *   这里**有意**不用 [repoCwd]：克隆永远落在工作区根或新建的独立工作区（目录得是空的），
     *   而「当前选中的仓库」是已经存在的仓库，克隆到它里面既不合语义也会撞上非空目录。
     *   由「克隆到新工作区」传入尚未切入的新目录，这样克隆失败时不会把用户的挂载点与
     *   会话一起带走（切工作区会触发 AI 页按工作区重选会话）。
     * @param onProgress 结构化克隆进度（见 [CloneProgressParser]）。
     */
    suspend fun cloneRepo(
        url: String,
        targetPath: String? = null,
        mode: CloneMode = CloneMode.SHALLOW,
        onProgress: (CloneProgress) -> Unit = {}
    ): String {
        val trimmedUrl = url.trim()
        val rootPath = targetPath ?: workspaceRoot()
        return GitHubCloneMirrors.executeWithMirrorFallback(
            originUrl = trimmedUrl,
            preferMirror = !AppProxy.isGlobalProxyActive(),
            runAttempt = { cloneUrl, fastFail ->
                val fullCommand = GitHubCloneMirrors.buildInPlaceCloneScript(
                    originUrl = trimmedUrl,
                    cloneUrl = cloneUrl,
                    mode = mode,
                    fastFailNetwork = fastFail,
                    quoteArg = ::shellQuote,
                )
                val output = StringBuilder()
                var exitCode: Int? = null
                engine.runCommandStream(
                    fullCommand,
                    rootPath,
                    CommandEngine.MAX_TIMEOUT_MS,
                    idleTimeoutMs = CLONE_IDLE_TIMEOUT_MS
                ).collect { event ->
                    when (event) {
                        is CommandEvent.Line -> {
                            output.appendLine(event.text)
                            CloneProgressParser.parse(event.text)?.let(onProgress)
                        }

                        is CommandEvent.Exit -> exitCode = event.code
                    }
                }
                val text = output.toString()
                if (exitCode != 0) throw GitCommandFailureException(text.ifBlank { "git 退出码 $exitCode" })
                text
            },
            onLogWarn = { FileLogger.w(TAG, it) },
            onLogInfo = { FileLogger.i(TAG, it) },
        )
    }

    /** 当前选中的仓库是否为浅克隆（`git rev-parse --is-shallow-repository`）。 */
    suspend fun isShallowRepository(): Boolean = runCatching {
        git("rev-parse", "--is-shallow-repository").trim() == "true"
    }.getOrDefault(false)

    /** 补全浅克隆仓库的完整历史（`git fetch --unshallow`）。 */
    suspend fun unshallow(): String =
        gitCheckedWithTimeout(CommandEngine.MAX_TIMEOUT_MS, "fetch", "--unshallow")

    /** 是否已配置至少一个远程仓库（`git remote` 输出非空）。拉取/推送前据此门控。 */
    suspend fun hasRemote(): Boolean = gitChecked("remote").lineSequence().any { it.isNotBlank() && it.none(Char::isWhitespace) }

    /** `git status` 聚合视图。 */
    suspend fun status(): GitStatus {
        val raw = gitChecked("status", "--porcelain=v1", "-b")
        val lines = raw.split('\n').map { it.removeSuffix("\r") }

        var branch = "(unknown)"
        var upstream: String? = null
        var isDetached = false
        var ahead = 0
        var behind = 0
        val staged = mutableListOf<GitFileChange>()
        val unstaged = mutableListOf<GitFileChange>()
        val untracked = mutableListOf<String>()
        val conflicted = mutableListOf<GitFileChange>()

        for (line in lines) {
            if (line.isBlank()) continue
            if (line.startsWith("## ")) {
                val header = line.removePrefix("## ")
                isDetached = header.startsWith("HEAD (no branch)")
                val tracking = header.substringBefore(" [")
                if (isDetached) {
                    branch = "HEAD"
                } else {
                    branch = tracking.substringBefore("...").ifBlank { tracking }
                    upstream = tracking.substringAfter("...", "").ifBlank { null }
                }
                val bracket = header.substringAfter(" [", "")
                if (bracket.isNotBlank()) {
                    bracket.removeSuffix("]").split(",").forEach { tok ->
                        val t = tok.trim()
                        val n = t.filter { it.isDigit() }.toIntOrNull() ?: 0
                        if (t.startsWith("ahead")) ahead = n
                        else if (t.startsWith("behind")) behind = n
                    }
                }
                continue
            }
            if (line.length < 4 || line[2] != ' ') continue
            val x = line[0]
            val y = line[1]
            if (x !in " MADRCUT?" || y !in " MADRCUT?") continue
            val path = gitStatusPath(x, y, line.substring(3))

            if (x == '?' && y == '?') {
                untracked.add(path)
                continue
            }
            // 未合并冲突（Unmerged）：UU, AA, DD, AU, UD, UA, DU 等
            val isConflict = x == 'U' || y == 'U' || (x == 'A' && y == 'A') || (x == 'D' && y == 'D')
            if (isConflict) {
                conflicted.add(GitFileChange(path, "$x$y", staged = false))
                continue
            }
            if (x != ' ' && x != '?') {
                staged.add(GitFileChange(path, x.toString(), staged = true))
            }
            if (y != ' ' && y != '?') {
                unstaged.add(GitFileChange(path, y.toString(), staged = false))
            }
        }
        val pendingOp = detectPendingOperation()
        val isMerging = pendingOp == GitPendingOperation.MERGE ||
            (pendingOp == GitPendingOperation.NONE && conflicted.isNotEmpty())
        return GitStatus(
            branch = branch,
            ahead = ahead,
            behind = behind,
            staged = staged,
            unstaged = unstaged,
            untracked = untracked,
            conflicted = conflicted,
            isMerging = isMerging,
            upstream = upstream,
            isDetached = isDetached,
            pendingOperation = pendingOp
        )
    }

    /** 本地 + 远程分支列表，当前分支高亮。 */
    suspend fun branches(): List<GitBranch> = loadAllRefs().branches

    /**
     * 仅拉本地分支的 refs-by-commit 映射（`for-each-ref refs/heads`，大仓库亚秒级），
     * 供首屏轻量快照的 graph 标注当前分支位置。远程分支与标签标注延迟到 BRANCHES tab 全量加载。
     */
    suspend fun localRefsOnly(): Map<String, List<GitGraphRef>> = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git("for-each-ref", "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)", "refs/heads")
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyMap()
        val result = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val isHead = parts[2].trim() == "*"
            result.getOrPut(parts[1]) { mutableListOf() }
                .add(GitGraphRef(parts[0], isBranch = true, isCurrent = isHead, isRemote = false))
        }
        result
    }

    /** 最近 [limit] 条提交。 */
    suspend fun log(limit: Int = 50): List<GitCommit> {
        val raw = git("log", "--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s", "-n", limit.toString())
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val parts = line.removeSuffix("\r").split('\u001f')
            if (parts.size < 5) null
            else GitCommit(parts[0], parts[1], parts[2], parts[3], parts[4])
        }
    }

    /**
     * 拓扑图视图：提交（含父哈希）+ 引用（分支/标签）+ 泳道布局。
     *
     * `git log --pretty=format:...%P` 在常规字段后追加父哈希列表（空格分隔，多个即合并提交）；
     * `git for-each-ref` 一次拿全部分支/标签及其指向的提交哈希与是否 HEAD。提交与引用解析后，
     * 在 [Dispatchers.Default] 上跑纯 Kotlin 泳道分配算法（见 [GitGraphBuilder]），产出 [GitGraph]。
     * 失败（非仓库/无提交）返回 [GitGraph.EMPTY]，不抛——UI 据空图显示空态。
     *
     * 首批加载取 [GRAPH_PAGE_SIZE] 条；[hasMore] 按本批返回条数是否达到页大小判定，UI 滚到底据此
     * 触发 [graphAppend] 追加下一页。提交数不足页大小时 hasMore=false，UI 不再显示加载更多。
     *
     * [refs] 为外部传入的 refs-by-commit 映射（来自 [loadAllRefs]），避免 graph 内部重复拉全量 refs。
     * 为空时 graph 不标注任何 ref（首屏轻量快照场景：只拉本地分支，远程/标签标注延迟到 BRANCHES tab）。
     */
    suspend fun graph(
        limit: Int = GRAPH_PAGE_SIZE,
        refs: Map<String, List<GitGraphRef>> = emptyMap()
    ): GitGraph =
        graphAppend(emptyList(), refs, limit)

    /**
     * 分页加载下一批提交并整体重算泳道布局。
     *
     * 从已加载数量处 `git log --skip=<existingCommits.size> -n <limit>` 取下一批提交，与 [existingCommits]
     * 合并为完整列表后整体调 [GitGraphBuilder] 重算布局——泳道分配依赖全局子父顺序，父提交可能跨批次
     * 指向已加载提交，单算新批次会让列号与旧布局冲突导致连线断裂，故必须整图重算。重算开销 O(已加载数)，
     * 移动端纯内存 Kotlin 计算毫秒级，可接受。
     *
     * 返回含全部已加载提交（旧+新）的完整 [GitGraph]，ViewModel 直接整体替换 state.graph；UI 的 LazyColumn
     * 因 `item(key=...)` 机制只增量重组新行不闪烁。[hasMore] = 新批次返回条数达到页大小（未到则历史末尾）。
     */
    suspend fun graphAppend(
        existingCommits: List<GraphCommit>,
        refs: Map<String, List<GitGraphRef>> = emptyMap(),
        limit: Int = GRAPH_PAGE_SIZE
    ): GitGraph = withContext(Dispatchers.Default) {
        val skip = existingCommits.size
        // --topo-order：父提交排在子提交之后。默认的提交时间序在跨分支合并后会出现
        // 「子先父后」的倒序，泳道连线会穿过本不该连的行；拓扑序让分页边界也稳定。
        val logRaw = runCatching { git("log", "--topo-order", "--pretty=format:%H%x1f%h%x1f%an%x1f%ar%x1f%s%x1f%P%x1f%b%x1e", "--skip", skip.toString(), "-n", limit.toString()) }
            .getOrDefault("")
        if (logRaw.startsWith("fatal:") && !isEmptyRepoFatal(logRaw)) {
            // 空仓库是正常的「没有提交」；其余 fatal（不是仓库、SSH 断开）必须抛出来——
            // 否则界面把「读失败」显示成「没有提交」，用户以为仓库空了。
            throw GitCommandFailureException(logRaw.lineSequence().first())
        }
        if (logRaw.isBlank() || logRaw.startsWith("fatal:")) {
            return@withContext if (existingCommits.isEmpty()) GitGraph.EMPTY
            else GitGraphBuilder.buildGraph(existingCommits, refs, hasMore = false)
        }

        val newCommits = GitGraphBuilder.parseGraphCommits(logRaw)
        if (newCommits.isEmpty() && existingCommits.isEmpty()) return@withContext GitGraph.EMPTY

        // 合并去重：新批次理论上不会与已加载重复（--skip 跳过已加载数量），但防御性按 hash 去重保顺序。
        val existingHashes = existingCommits.mapTo(HashSet()) { it.hash }
        val merged = existingCommits + newCommits.filter { it.hash !in existingHashes }
        GitGraphBuilder.buildGraph(merged, refs, hasMore = newCommits.size >= limit)
    }

    /**
     * 一次拉取全部分支/标签及其指向的提交哈希，解析为三份切面：[AllRefs.branches] 列表、[AllRefs.tags] 列表、
     * [AllRefs.refsByCommit] 映射。`branches()`、`listTags()`、graph 的 refs 标注共用此一次调用，
     * 消除原先三条独立 `for-each-ref`/`tag` 命令（大仓库各 8-20s）。
     *
     * `%(refname:short)` 短名、`%(objectname)` 指向的完整哈希、`%(HEAD)` 标记当前分支（输出 `*` 或空）。
     * 本地分支（refs/heads）isRemote=false，远程分支（refs/remotes）isRemote=true，标签（refs/tags）isBranch=false。
     * 标签按 refname 倒序（纯字符串比较，不读对象内容），避免 `--sort=-creatordate` 遍历所有 tag 对象的 8s 开销。
     */
    data class AllRefs(
        val branches: List<GitBranch>,
        val tags: List<GitTag>,
        val refsByCommit: Map<String, List<GitGraphRef>>
    )

    suspend fun loadAllRefs(): AllRefs = withContext(Dispatchers.Default) {
        val raw = runCatching {
            git(
                "for-each-ref",
                "--format=%(refname:short)\u001f%(objectname)\u001f%(HEAD)\u001f%(refname)\u001f%(upstream:short)\u001f%(upstream:track)",
                "refs/heads", "refs/remotes", "refs/tags"
            )
        }.getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext AllRefs(emptyList(), emptyList(), emptyMap())
        val branches = mutableListOf<GitBranch>()
        val tags = mutableListOf<GitTag>()
        val refsByCommit = mutableMapOf<String, MutableList<GitGraphRef>>()
        for (line in raw.split('\n')) {
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) continue
            val parts = l.split('\u001f')
            if (parts.size < 4) continue
            val name = parts[0]
            val hash = parts[1]
            val isHead = parts[2].trim() == "*"
            val refname = parts[3]
            val upstream = parts.getOrNull(4)?.ifBlank { null }
            val track = parts.getOrNull(5).orEmpty()
            val ahead = Regex("ahead (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val behind = Regex("behind (\\d+)").find(track)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val isRemote = refname.startsWith("refs/remotes")
            val isBranch = refname.startsWith("refs/heads") || isRemote
            refsByCommit.getOrPut(hash) { mutableListOf() }
                .add(GitGraphRef(name, isBranch, isHead && !isRemote, isRemote))
            if (isBranch) {
                branches.add(GitBranch(name, current = isHead && !isRemote, remote = isRemote, upstream = upstream, ahead = ahead, behind = behind))
            } else {
                // 标签：objectname 取短哈希（前 7 位）与原 listTags 行为一致。
                tags.add(GitTag(name, hash.take(7)))
            }
        }
        // for-each-ref 默认按 refname 排序（本地分支、远程分支、标签各自有序），标签再倒序与原行为对齐。
        tags.reverse()
        AllRefs(branches, tags, refsByCommit)
    }

    /**
     * 某次提交改动的文件清单。用 `diff-tree --root` 以兼容无父的根提交；`--no-renames` 让重命名
     * 退化为「删除旧 + 新增新」，状态码取首字符即可复用 [com.aharou.feature.git.domain.model.GitFileChange]。
     * 返回空列表表示该提交无文件改动（如空提交）。
     */
    suspend fun commitFiles(hash: String): List<GitFileChange> {
        val raw = git("diff-tree", "--no-commit-id", "-r", "--root", "--name-status", "--no-renames", hash)
        return withContext(Dispatchers.Default) {
            raw.lineSequence().mapNotNull { line ->
                val l = line.removeSuffix("\r").trim()
                val tab = l.indexOf('\t')
                if (l.isBlank() || tab < 0) null
                else {
                    val status = l.substring(0, tab).trim()
                    val path = unquoteGitPath(l.substring(tab + 1).trim())
                    GitFileChange(path, status, staged = false)
                }
            }.toList()
        }
    }

    suspend fun stage(path: String) = gitChecked("add", "--", path)
    suspend fun unstage(path: String) = gitChecked("reset", "HEAD", "--", path)
    suspend fun stageAll() = gitChecked("add", "-A")
    suspend fun unstageAll() = gitChecked("reset")
    suspend fun commit(message: String, amend: Boolean = false) =
        if (amend) gitChecked("commit", "--amend", "-m", message)
        else gitChecked("commit", "-m", message)

    /**
     * 获取用于 AI 生成提交信息的差异文本。
     * 优先获取暂存区差异（`git diff --cached`）；如果暂存区为空，则获取工作区差异（`git diff`）。
     */
    suspend fun diffForCommitMessage(): String {
        val staged = gitRaw(arrayOf("diff", "--cached", "--no-color", "--no-ext-diff"))
        if (staged.isNotBlank() && !staged.startsWith("fatal:")) return staged
        val worktree = gitRaw(arrayOf("diff", "--no-color", "--no-ext-diff"))
        return if (!worktree.startsWith("fatal:")) worktree else ""
    }

    /**
     * 回退单个文件的未暂存改动：把工作区还原成暂存区内容（`git checkout -- <path>`），
     * 被删除的文件由此重新出现。用 `checkout` 而非 `restore`——后者需 git 2.23+，
     * 远程 SSH 模式下服务器 git 可能更老。
     */
    suspend fun revertWorktree(path: String): String = gitChecked("checkout", "--", path)

    /**
     * 回退单个文件的全部改动（已暂存 + 未暂存），还原到上次提交：先 `reset` 让索引回到 HEAD，
     * 再从索引还原工作区。文件在 HEAD 中不存在时（新增文件）reset 已让它退回未跟踪，
     * 此时跳过 checkout——否则 git 会以 `pathspec did not match` 失败。
     * 仓库尚无任何提交时无 HEAD 可比，只能 `rm --cached` 退回未跟踪。
     */
    suspend fun revertToHead(path: String): String {
        if (!hasHead()) return gitChecked("rm", "-q", "--cached", "--", path)
        gitChecked("reset", "-q", "HEAD", "--", path)
        return if (existsInHead(path)) gitChecked("checkout", "--", path) else ""
    }

    /**
     * 回退全部未暂存改动。pathspec `:/` 指仓库根，工作区是仓库子目录时也能覆盖全仓库改动
     * （`--  .` 只作用于当前目录）。已暂存的内容不受影响。
     */
    suspend fun revertAllWorktree(): String = gitChecked("checkout", "--", ":/")

    /**
     * 删除未跟踪的文件或目录（`git clean -f -d`）。`-d` 覆盖 status 折叠成一行的新目录；
     * 不带 `-x`，被 .gitignore 忽略的文件保持不动。这些文件从未进入版本库，删除后 git 无法恢复。
     */
    suspend fun deleteUntracked(path: String): String = gitChecked("clean", "-f", "-d", "--", path)

    /**
     * 某个未跟踪目录下的未跟踪文件清单。`git status` 默认把新目录折叠成 `dir/` 一行，
     * 里面的文件不单独列出；UI 展开该目录时按需调用此方法，避免 `-uall` 在大目录下一次列出上千条。
     */
    suspend fun untrackedFilesIn(dir: String): List<String> {
        val raw = git("ls-files", "--others", "--exclude-standard", "--", dir)
        if (raw.isBlank() || raw.startsWith("fatal:")) return emptyList()
        return raw.split('\n').mapNotNull { it.removeSuffix("\r").trim().ifBlank { null } }
            .map { unquoteGitPath(it) }
    }

    /** 仓库是否已有提交（HEAD 可解析）。空仓库里 `reset HEAD` / `ls-tree HEAD` 都会失败。 */
    private suspend fun hasHead(): Boolean =
        runCatching { git("rev-parse", "--verify", "HEAD").trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /** 指定路径在 HEAD 提交中是否存在。 */
    private suspend fun existsInHead(path: String): Boolean =
        runCatching { git("ls-tree", "HEAD", "--", path).trim() }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("fatal") }

    /**
     * 拉取：直接 `git pull`，凭据由容器 `credential.helper` 链自动注入——`store` 命中已有凭据秒过，
     * 未命中时自定义 helper 经文件 IPC 触发 app 弹窗回填，git 自动续跑（见 [CredentialRequestBridge]）。
     * 故不再在此预查 host 凭据：三端（UI/终端/AI）共用同一 helper 兜底，逻辑单一来源。remote 不存在
     * 或真实失败由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun pull(): String = gitChecked("pull")

    suspend fun push(): String {
        val branch = firstPushBranch() ?: return gitChecked("push")
        val remote = configuredRemote("branch.$branch.pushRemote") ?: configuredRemote("remote.pushDefault")
            ?: configuredRemote("branch.$branch.remote") ?: gitChecked("remote").lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() && it.none(Char::isWhitespace) }.toList()
                .let { if ("origin" in it) "origin" else it.singleOrNull() }
        // 多个远端都不是默认目标时交给 Git 自己裁决，不能按字母顺序猜一个。
        return if (remote == null) gitChecked("push", "--set-upstream")
        else gitChecked("push", "--set-upstream", "--", remote, branch)
    }

    private suspend fun configuredRemote(key: String): String? {
        val cmd = buildGitCommand(arrayOf("config", "--get", key))
        val result = engine.runCommandSyncUnbounded(cmd, repoCwd())
        if (result.outputTruncated) throw GitOutputTooLargeException()
        if (result.exitCode == 1) return null
        if (result.exitCode != 0) throw GitCommandFailureException(result.output)
        return result.output.lineSequence().first().trim().ifEmpty { null }
    }

    /** 空仓库时 `git log` 的 fatal 文案（这几种属于「还没有提交」，不是读失败）。 */
    private fun isEmptyRepoFatal(raw: String): Boolean {
        val lower = raw.lowercase()
        return lower.contains("does not have any commits yet") ||
            lower.contains("bad default revision") ||
            lower.contains("unknown revision")
    }

    // 用同一份机器输出判断当前分支和上游，不依赖 Git 本地化后的 fatal 文案。
    private suspend fun firstPushBranch(): String? {
        val refs = gitChecked("for-each-ref", "--format=%(HEAD)%(refname)%09%(upstream)", "refs/heads")
        val head = refs.lineSequence().firstOrNull { it.startsWith("*refs/heads/") } ?: return null
        if ('\t' !in head || head.substringAfter('\t').isNotEmpty()) return null
        return head.substringBefore('\t').removePrefix("*refs/heads/").ifEmpty { null }
    }

    suspend fun isFirstPushOfMaster(): Boolean = firstPushBranch() == "master"

    /** 将当前 master 分支重命名为 main 并执行首次推送。 */
    suspend fun renameMasterToMainAndPush(): String {
        renameBranch("master", "main")
        return push()
    }

    /** 本地标签列表，按创建时间倒序（最新在前）。 */
    suspend fun listTags(): List<GitTag> = loadAllRefs().tags

    /**
     * 创建新分支。name 为新分支名；startPoint 为基准分支名（null/空 → 从当前 HEAD）；
     * checkout=true 则创建并切换（`git checkout -b`），否则仅创建不切换（`git branch`）。
     * 起点不存在或分支名非法时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun createBranch(name: String, startPoint: String?, checkout: Boolean): String {
        return if (checkout) {
            if (startPoint.isNullOrBlank()) gitChecked("checkout", "-b", name)
            else gitChecked("checkout", "-b", name, startPoint)
        } else {
            if (startPoint.isNullOrBlank()) gitChecked("branch", name)
            else gitChecked("branch", name, startPoint)
        }
    }

    /**
     * 安全删除本地分支（`git branch -d`）：仅删除已合并到上游的分支，未合并时 git 报错
     * 由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。当前分支不可删（git 自身拦截）。
     */
    suspend fun deleteBranch(name: String): String = gitChecked("branch", "-d", name)

    /**
     * 重命名本地分支（`git branch -m <old> <new>`）。当前分支也可重命名：传单参数 `git branch -m <new>`
     * 重命名当前分支；这里统一用双参数形式，由上层保证 oldName 非空。名字非法或已存在时由 [gitChecked]
     * 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun renameBranch(oldName: String, newName: String): String =
        gitChecked("branch", "-m", oldName, newName)

    /**
     * 创建轻量标签（`git tag <name>`），指向当前 HEAD 或指定提交。
     */
    suspend fun createTag(name: String, commitHash: String? = null): String =
        if (commitHash.isNullOrBlank()) gitChecked("tag", name)
        else gitChecked("tag", name, commitHash)

    /**
     * 重置当前分支到指定提交。
     * [mode] 可以是 "soft" 或 "mixed"。
     */
    suspend fun resetToCommit(commitHash: String, mode: String = "mixed"): String =
        gitChecked("reset", "--$mode", commitHash)

    /** 提交前门禁：脚本探测与执行都在 [PreCommitChecker]，这里只负责把当前仓库目录传进去。 */
    suspend fun runPreCommitChecks(): PreCommitChecker.Result = preCommitChecker.run(repoCwd())

    /**
     * 将忽略规则追加到工作区的 .gitignore 文件中。
     * 无论 .gitignore 是否已存在均可自动创建与追加；通过 engine 执行以同时兼容本地与远程模式。
     */
    suspend fun addToGitignore(pattern: String): String {
        val normalized = pattern.trim()
        if (normalized.isBlank()) return ""
        // 先检查 .gitignore 是否已有该规则
        val checkCmd = "grep -F -x -- ${shellQuote(normalized)} .gitignore"
        val checkResult = engine.runCommandSyncUnbounded(checkCmd, repoCwd())
        if (checkResult.exitCode == 0) return normalized // 已存在，无需重复追加

        // 不存在则通过 printf 安全追加（如果文件不存在则自动创建）
        val appendCmd = "printf '%s\\n' ${shellQuote(normalized)} >> .gitignore"
        val appendResult = engine.runCommandSyncUnbounded(appendCmd, repoCwd())
        if (appendResult.exitCode != 0) {
            throw GitCommandFailureException(appendResult.output.ifBlank { "写入 .gitignore 失败" })
        }
        return normalized
    }

    /**
     * 删除本地标签（`git tag -d <name>`）。不存在时由 [gitChecked] 据退出码抛 [GitCommandFailureException]，上层 toast。
     */
    suspend fun deleteTag(name: String): String = gitChecked("tag", "-d", name)

    /**
     * 删除远程分支（`git push <remote> --delete <branch>`）。ref 形如 `origin/feature`，拆出 remote 与分支名；
     * 无 remote 前缀时按 `origin` 兜底。会改远端，失败由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun deleteRemoteBranch(ref: String): String {
        val remote = ref.substringBefore('/', "origin")
        val branch = ref.substringAfter('/', ref)
        return gitChecked("push", remote, "--delete", branch)
    }

    /**
     * 探测当前挂起的冲突/中断操作类型：合并 / 变基 / 遴选。
     * 通过 `git rev-parse --git-path` 一次查出 MERGE_HEAD / REBASE_HEAD / CHERRY_PICK_HEAD / rebase-merge / rebase-apply
     * 在当前仓库（含 worktree 与 submodule）中的真实路径，再在 shell 中判断存在性。
     */
    private suspend fun detectPendingOperation(): GitPendingOperation {
        val rawPaths = runCatching {
            git(
                "rev-parse",
                "--git-path", "MERGE_HEAD",
                "--git-path", "REBASE_HEAD",
                "--git-path", "CHERRY_PICK_HEAD",
                "--git-path", "rebase-merge",
                "--git-path", "rebase-apply"
            )
        }.getOrDefault("")
        val paths = rawPaths.lineSequence()
            .map { it.removeSuffix("\r").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("fatal:") }
            .toList()
        if (paths.size < 3) return GitPendingOperation.NONE
        val mergePath = paths[0]
        val rebaseHeadPath = paths[1]
        val cherryPickPath = paths[2]
        val rebaseMergeDir = paths.getOrNull(3)
        val rebaseApplyDir = paths.getOrNull(4)

        val probeCmd = buildString {
            append("[ -f ").append(shellQuote(mergePath)).append(" ] && echo MERGE")
            append("; [ -f ").append(shellQuote(rebaseHeadPath)).append(" ]")
            if (!rebaseMergeDir.isNullOrBlank()) append(" || [ -d ").append(shellQuote(rebaseMergeDir)).append(" ]")
            if (!rebaseApplyDir.isNullOrBlank()) append(" || [ -d ").append(shellQuote(rebaseApplyDir)).append(" ]")
            append(" && echo REBASE")
            append("; [ -f ").append(shellQuote(cherryPickPath)).append(" ] && echo CHERRY_PICK")
            append("; true")
        }
        val probeOut = runCatching { engine.runCommandSyncUnbounded(probeCmd, repoCwd()).output }.getOrDefault("")
        val tags = probeOut.lineSequence().map { it.trim() }.toSet()
        return when {
            "REBASE" in tags -> GitPendingOperation.REBASE
            "CHERRY_PICK" in tags -> GitPendingOperation.CHERRY_PICK
            "MERGE" in tags -> GitPendingOperation.MERGE
            else -> GitPendingOperation.NONE
        }
    }

    /**
     * 切换到指定分支或标签。branch 可以是本地分支名、远程分支名或 tag 名。
     * 远程分支用 `git checkout -b <local> <remote>` 创建本地跟踪分支，去掉远程前缀（如 origin/）。
     */
    suspend fun checkout(branch: String, isRemote: Boolean): String {
        return if (isRemote) {
            val localName = branch.substringAfter('/', branch)
            gitChecked("checkout", "-b", localName, "--track", branch)
        } else {
            gitChecked("checkout", branch)
        }
    }

    /**
     * 合并指定分支到当前分支。
     * [branch] 为目标分支名。
     * [noFf] 为 true 时即使可快进也强制生成合并提交（`--no-ff`）。
     * 遇到冲突或脏工作区时由 [gitChecked] 抛 [GitCommandFailureException]。
     */
    suspend fun mergeBranch(branch: String, noFf: Boolean = false): String {
        return if (noFf) gitChecked("merge", "--no-ff", branch)
        else gitChecked("merge", branch)
    }

    /**
     * 中止当前进行中的合并（`git merge --abort`）。
     */
    suspend fun abortMerge(): String = gitChecked("merge", "--abort")

    /** 中止当前进行中的变基（`git rebase --abort`）。 */
    suspend fun abortRebase(): String = gitChecked("rebase", "--abort")

    /** 中止当前进行中的遴选（`git cherry-pick --abort`）。 */
    suspend fun abortCherryPick(): String = gitChecked("cherry-pick", "--abort")

    /** 根据当前挂起操作类型中止对应操作，避免 rebase/cherry-pick 冲突误跑 `git merge --abort`。 */
    suspend fun abortPendingOperation(operation: GitPendingOperation? = null): String {
        val op = operation?.takeIf { it != GitPendingOperation.NONE } ?: detectPendingOperation()
        return when (op) {
            GitPendingOperation.REBASE -> abortRebase()
            GitPendingOperation.CHERRY_PICK -> abortCherryPick()
            GitPendingOperation.MERGE, GitPendingOperation.NONE -> abortMerge()
        }
    }

    /**
     * 冲突文件采用我方版本（当前分支）：`git checkout --ours` 用索引第 2 阶段的内容覆盖工作区，
     * 再 `git add` 标记该文件冲突已解决。会丢掉工作区里那份带冲突标记的文本，故 UI 侧须先二次确认。
     */
    suspend fun resolveConflictWithOurs(path: String): String = resolveConflict(path, "ours")

    /** 冲突文件采用对方版本（被合并进来的分支），语义同 [resolveConflictWithOurs]。 */
    suspend fun resolveConflictWithTheirs(path: String): String = resolveConflict(path, "theirs")

    private suspend fun resolveConflict(path: String, side: String): String {
        val output = gitChecked("checkout", "--$side", "--", path)
        gitChecked("add", "--", path)
        return output
    }

    /**
     * 列出所有储藏记录。
     */
    suspend fun stashList(): List<GitStash> = withContext(Dispatchers.Default) {
        val raw = runCatching { git("stash", "list", "--pretty=format:%gd%x1f%s%x1f%ar") }
            .getOrDefault("")
        if (raw.isBlank() || raw.startsWith("fatal:")) return@withContext emptyList()
        raw.split('\n').mapNotNull { line ->
            val l = line.removeSuffix("\r").trim()
            if (l.isBlank()) return@mapNotNull null
            val parts = l.split('\u001f')
            if (parts.size < 3) null
            else GitStash(index = parts[0], message = parts[1], date = parts[2])
        }
    }

    /**
     * 储藏工作区改动。
     * [message] 可选说明；[includeUntracked] 为 true 时包含未跟踪文件（`-u`）。
     */
    suspend fun stashSave(message: String? = null, includeUntracked: Boolean = false): String {
        val args = mutableListOf("stash", "push")
        if (includeUntracked) args.add("-u")
        if (!message.isNullOrBlank()) {
            args.add("-m")
            args.add(message.trim())
        }
        return gitChecked(*args.toTypedArray())
    }

    /**
     * 弹出指定储藏（应用并删除），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashPop(index: String = "stash@{0}"): String =
        gitChecked("stash", "pop", index)

    /**
     * 应用指定储藏（保留记录），默认为最近的一条 `stash@{0}`。
     */
    suspend fun stashApply(index: String = "stash@{0}"): String =
        gitChecked("stash", "apply", index)

    /**
     * 丢弃指定储藏，默认为 `stash@{0}`。
     */
    suspend fun stashDrop(index: String = "stash@{0}"): String =
        gitChecked("stash", "drop", index)

    /**
     * 清空所有储藏记录。
     */
    suspend fun stashClear(): String = gitChecked("stash", "clear")

    /**
     * 写入提交署名，**优先项目级**：当前工作区（~/workspace/.git/config）已有项目级署名时写 local，
     * 否则写 global（容器 `GIT_CONFIG_GLOBAL=/root/.aicode/.gitconfig`，持久挂载，跨 rootfs 升级不丢）作默认。
     * 这样 UI 与终端 `git config user.name` 读到的同一份——优先项目级、无则退全局，对齐 git 自身解析顺序。
     * 空值跳过对应项不动现有配置。由 UI 在用户保存身份时显式调用。
     */
    suspend fun setUserIdentity(name: String, email: String) {
        if (name.isNotBlank()) gitChecked("config", if (hasLocalConfig("user.name")) "--local" else "--global", "user.name", name)
        if (email.isNotBlank()) gitChecked("config", if (hasLocalConfig("user.email")) "--local" else "--global", "user.email", email)
    }

    /** 当前工作区是否有项目级（`--local`）配置值。非 git 仓库或无值时返回 false。 */
    private suspend fun hasLocalConfig(key: String): Boolean =
        runCatching { git("config", "--local", "--get", key).trim() }.getOrDefault("").isNotBlank()

    /** 读取 git 当前实际生效的 user.name（按 git 解析顺序：local→global→system），UI 回显与提交按钮判空用。失败返回空串。 */
    suspend fun getUserName(): String =
        runCatching { git("config", "--get", "user.name").trim() }.getOrDefault("").removeSuffix("\r")

    /** 读取 git 当前实际生效的 user.email（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getUserEmail(): String =
        runCatching { git("config", "--get", "user.email").trim() }.getOrDefault("").removeSuffix("\r")

    /**
     * 写入仓库地址 remote.origin.url，**仅写项目级**：remote.origin.url 是单个仓库的远端地址，
     * 与 user.name/email 这种「身份默认值」不同——它绝不该写 global。一旦写进 global，后续 `git clone`
     * 任何新仓库时，git 会同时解析出全局与 clone 写入的 local 两个 origin.url，导致 fetch 走全局旧值、
     * push 出现多条指向不同仓库的条目（实测复现），clone 下来的仓库 fetch 到的是错误仓库。
     *
     * 故此处始终写 `--local`（当前工作区须是 git 仓库），非仓库时抛 [GitCommandFailureException] 提示用户，
     * 不再退到 global 兑底。同时顺手清掉全局可能残留的 remote.origin.url（历史版本误写下的），一次性消除污染。
     */
    suspend fun setRepoUrl(url: String) {
        if (url.isNotBlank()) {
            gitChecked("config", "--local", "remote.origin.url", url)
        } else {
            // 空值删除 local 的 remote.origin.url，git config --unset 对不存在的 key 返回非零但不影响其它配置
            runCatching { gitChecked("config", "--local", "--unset", "remote.origin.url") }
        }
        // 清除全局残留的 remote.origin.url（历史误写），避免污染后续 git clone 等命令。
        runCatching { git("config", "--global", "--unset", "remote.origin.url") }
    }

    /** 读取 git 当前实际生效的 remote.origin.url（local→global→system），UI 回显与编辑框初值。失败返回空串。 */
    suspend fun getRepoUrl(): String =
        runCatching { git("config", "--get", "remote.origin.url").trim() }.getOrDefault("").removeSuffix("\r")

    /**
     * 读取指定 ref（提交/分支/标签）下某文件的完整内容（`git show <ref>:<path>`）。
     * 用于提交文件 diff：取 `<hash>^:<path>`（改动前）与 `<hash>:<path>`（改动后）对比。
     * 文件在指定 ref 不存在时（如新增文件的首个提交）git 报错输出 `fatal:`，此处检测到即返回空串，
     * 上层据空串判定为「新增/删除」，整个文件按全增或全删呈现。
     */
    suspend fun showFileContent(ref: String, path: String): String {
        if (refBlobSize("$ref:$path") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", "$ref:$path")
        // git show 对不存在的路径输出 fatal 到 stderr，runCommandSync 合并了 stdout+stderr。
        // 检测到 fatal 前缀视为该版本无此文件，返回空串让 diff 按全增/全删处理。
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    /** 指定 ref 下文件（`<ref>:<path>` / `:<path>`）的字节数；取不到（不存在/非法 ref）时返回 0。 */
    private suspend fun refBlobSize(spec: String): Long =
        runCatching { git("cat-file", "-s", spec).trim().toLong() }.getOrDefault(0L)

    /**
     * 读取工作区当前文件内容。用于工作区改动 diff：优先与暂存区（index）对比看出未暂存改动。
     * 文件不存在或读取失败返回空串。
     *
     * 本地模式工作区就在 app 私有目录，直接用 [java.io.File] 读最快；远程 SSH 模式下
     * [WorkspaceRepository.currentPath] 是远端绝对路径，本地 File 读不到（会静默变空串，
     * diff 显示成整文件删除），故退回在执行后端里先用 `wc -c` 做 2 MB 预检再 `cat` 取内容。
     */
    suspend fun worktreeFileContent(path: String): String {
        val local = withContext(Dispatchers.IO) {
            runCatching {
                java.io.File(repoCwd(), path)
                    .takeIf { it.isFile }
                    ?.also { if (it.length() > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException() }
                    ?.readText()
            }.getOrElse { e ->
                if (e is GitOutputTooLargeException) throw e
                null
            }
        }
        if (local != null) return local
        val quoted = shellQuote(path)
        val sizeResult = engine.runCommandSyncUnbounded(
            "if [ -f $quoted ]; then wc -c < $quoted; fi",
            repoCwd()
        )
        val remoteBytes = sizeResult.output.trim().toLongOrNull() ?: 0L
        if (remoteBytes > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val result = engine.runCommandSyncUnbounded(
            "cat -- $quoted",
            repoCwd()
        )
        if (result.outputTruncated) throw GitOutputTooLargeException()
        return if (result.exitCode == 0) result.output else ""
    }

    /** 指定路径在暂存区（index）是否存在记录（含空文件）；用于区分工作区 diff 基线应取 index 还是回退 HEAD。 */
    suspend fun hasIndexEntry(path: String): Boolean =
        runCatching { git("ls-files", "--error-unmatch", "--", path) }
            .getOrDefault("")
            .let { it.isNotBlank() && !it.startsWith("error:") && !it.startsWith("fatal:") }

    /** 读取暂存区当前文件内容（index）。文件尚未暂存时返回空串。 */
    suspend fun indexFileContent(path: String): String {
        if (refBlobSize(":$path") > MAX_DIFF_FILE_BYTES) throw GitOutputTooLargeException()
        val out = git("show", ":$path")
        return if (out.startsWith("fatal:") || out.startsWith("error:")) "" else out
    }

    private fun shellQuote(arg: String): String = shellQuoteGitArg(arg)
}
