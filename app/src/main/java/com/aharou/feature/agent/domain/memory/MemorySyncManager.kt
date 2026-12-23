package com.aharou.feature.agent.domain.memory

import com.aharou.core.memory.AharouMemoryStore
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "MemorySyncManager"

/** 容器内的工作树：bind 自宿主 `filesDir/aharou/memory-repo`（`files/aharou` → `/root/.aharou`）。 */
private const val CONTAINER_REPO_DIR = "/root/.aharou/memory-repo"

/**
 * 容器里的 git 凭据 helper。
 *
 * 容器初始化的 includeIf 只覆盖 `$HOME/workspace/` 与 `$HOME/.aharou/memory/`，本工作树不在其中，
 * 不在这里补一条仓库级 helper，push 就会以 `could not read Username for 'https://…'` 失败。
 */
private const val CREDENTIAL_HELPER = "/root/.aicode/git-credential-aicode"

/** 提交与 rebase 的署名：仓库是用户的，不用写进仓库配置。 */
private const val GIT_AUTHOR_NAME = "Aharou"
private const val GIT_AUTHOR_EMAIL = "aharou@local"

/** 仓库里全局记忆的子目录。 */
private const val GLOBAL_DIR = "global"

/** 仓库里项目记忆的子目录，下面按 `<项目名-短哈希>` 分。 */
private const val PROJECTS_DIR = "projects"

/** 远程工作区的项目记忆在仓库里的目录前缀。 */
private const val REMOTE_PREFIX = "remote-"

/** 冲突归档的子目录名，与 `MemorySource` 的归档目录同名（`archive/`）。 */
private const val ARCHIVE_DIR = "archive"

/** 冲突归档的前缀：与记忆自身的归档条目区分开，避免重名互相覆盖。 */
private const val REMOTE_ARCHIVE_PREFIX = "remote-"

/** 一轮 rebase 冲突最多处理几轮，异常情况下防止空转。 */
private const val MAX_REBASE_ROUNDS = 10

/** frontmatter 里已声明待确认：这些条目不重复追加冲突标记，否则每次同步都会叠一层日期。 */
private val PENDING_LINE = Regex("(?im)^pending:\\s*true\\s*\$")

/**
 * 一次同步的结果。
 *
 * @param success 是否成功。
 * @param message 给用户看的一句话（成功时含收集数、补回数、冲突数、疑似删除数）。
 * @param collected 本轮收进仓库的本地文件数（**新增与更新合并计数**）。
 * @param conflicts 本轮已处理的冲突数，含一侧删除、另一侧修改的冲突。
 * @param pendingDeletions 上次提交里存在、本机仍在且未改动、但远端已不存在的条目（仓库相对路径），
 *   疑似在其他设备被删除；**仅报告，不执行任何删除**，删不删由用户决定。
 * @param collectedFiles 本轮实际写盘的文件（仓库相对路径，新增与更新合并），供 `memory sync` 列出明细。
 * @param unchangedSkipped 收集时内容与本机相同、因此未写盘的条目数。
 * @param localKept 分发时因本机改过而按规则保留本机版本、没拿仓库版本覆盖的条目数。
 * @param failedWrites 写盘失败项（「仓库相对路径：原因」），收集与分发两阶段合并。
 */
data class MemorySyncOutcome(
    val success: Boolean,
    val message: String,
    val collected: Int = 0,
    val conflicts: Int = 0,
    val pendingDeletions: List<String> = emptyList(),
    val collectedFiles: List<String> = emptyList(),
    val unchangedSkipped: Int = 0,
    val localKept: Int = 0,
    val failedWrites: List<String> = emptyList(),
)

/**
 * 把记忆同步到用户自己的 git 仓库。
 *
 * 仓库是一个**收集桶**，不等于任何一处记忆目录：同步时把全局记忆与各工作区的项目记忆分别拷进
 * `global/` 与 `projects/<项目名-短哈希>/`，再提交推送；拉取后按「本机未改动才覆盖」补回本机
 * （本机真实删除的条目会同步成仓库里的删除，不会再被补回）。
 *
 * 为什么不沿用「仓库根就是记忆目录」：那只能是单一目录。项目记忆散在各工作区下，要一起走就得有汇合点。
 * 代价是仓库里存的是副本。合并语义以 **base = 上次提交** 为准（本轮 collect 之前的工作树内容，
 * 也就是上一轮 push 之后、本轮 pull 之前那一刻）：本机改、远端改由 git 三方判定；
 * 两侧都改且不同则**保留本机版本继续推、远端版本另存进该条目的 `archive/`**，
 * 并给双方都标上待确认，绝不静默覆盖本机改动、也不让远端改动无声消失。
 *
 * 远端凭据由容器里的 credential helper 提供，作用域靠容器初始化的 includeIf（见 env-common.sh）。
 */
@Singleton
class MemorySyncManager private constructor(
    private val engine: CommandEngine,
    private val settings: MemorySyncSettings,
    private val memoryStore: AharouMemoryStore,
    private val workspaceRepository: WorkspaceRepository,
    private val containerInstaller: ContainerInstaller,
) {
    /**
     * 注入本地 [LinuxContainerEngine] 而非全局 [CommandEngine]：
     * 记忆工作树固定挂载在手机本地容器的 `/root/.aharou/memory-repo`，直连本地容器即可让用户在远程 SSH 工作区下照常同步。
     */
    @Inject
    constructor(
        localEngine: LinuxContainerEngine,
        settings: MemorySyncSettings,
        memoryStore: AharouMemoryStore,
        workspaceRepository: WorkspaceRepository,
        containerInstaller: ContainerInstaller,
    ) : this(
        engine = localEngine,
        settings = settings,
        memoryStore = memoryStore,
        workspaceRepository = workspaceRepository,
        containerInstaller = containerInstaller,
    )

    internal constructor(
        engine: CommandEngine,
        settings: MemorySyncSettings,
        memoryStore: AharouMemoryStore,
        workspaceRepository: WorkspaceRepository,
        containerInstaller: ContainerInstaller,
        @Suppress("UNUSED_PARAMETER") unusedModeHolder: Any? = null,
    ) : this(engine, settings, memoryStore, workspaceRepository, containerInstaller)

    /**
     * 进程内互斥：UI（MemorySyncViewModel）与 WorkManager 的 Worker 同进程、共享同一个单例，
     * 两条路径会同时戳同一棵 git 工作树。拿不到锁立即返回，不排队——排队只会让后到的那次
     * 对着刚被改过的工作树再跑一遍，徒增一次空转。
     */
    private val syncMutex = Mutex()
    // aharouDir 固定为 Context.filesDir 下的 aharou，不能从可配置的工作区路径推断信任边界。
    private val files by lazy { MemorySyncFiles(containerInstaller.aharouDir.parentFile) }

    /** 同步一次：拿锁 → 收集 → 提交 → 拉取合并 → 推送 → 补回本机缺的。 */
    suspend fun sync(): MemorySyncOutcome {
        if (!syncMutex.tryLock()) return MemorySyncOutcome(false, "已有同步正在进行中")
        return try {
            syncLocked()
        } finally {
            // 异常路径也要放锁，否则一次崩溃就把后续所有同步永久挡在门外。
            syncMutex.unlock()
        }
    }

    private suspend fun syncLocked(): MemorySyncOutcome = withContext(Dispatchers.IO) {
        val url = settings.repoUrl
        if (url.isBlank()) return@withContext finish(MemorySyncOutcome(false, "还没有填记忆仓库地址"))
        val branch = settings.branch
        var collectDetail = CollectDetail()
        var distributeDetail = DistributeDetail()
        var conflicts = 0
        var archivedRemote = 0
        try {
            val repoDir = files.directory(repoDir())
            files.checked(repoDir, GLOBAL_DIR)
            files.checked(repoDir, PROJECTS_DIR)
            // 上一次异常中断可能把工作树留在 rebase / merge 中间态；先收干净，
            // 否则 base 快照会掺进冲突标记、提交也会把冲突标记当内容写进仓库。
            abortInterruptedState(repoDir)
            migrateLegacyLayout(repoDir)
            writeGitIgnore(repoDir)
            // base = 本轮 collect 之前的仓库内容 = 上次提交（上一轮 push 之后、本轮 pull 之前的那一刻），
            // 用来判定「上次提交里存在、本次两边都没有」的疑似删除条目。
            val basePaths = repoPathsUnder(repoDir, GLOBAL_DIR) + repoPathsUnder(repoDir, PROJECTS_DIR)
            // 固定本轮目录映射，避免网络等待期间切换工作区后把旧快照用于另一目录。
            val roots = localRoots()
            val locallyModified = mutableSetOf<String>()
            collectDetail = collect(repoDir, roots, locallyModified)
            if (collectDetail.failed.isNotEmpty()) {
                return@withContext finish(outcomeOf(false, "记忆收集失败：${collectDetail.failed.first()}", collectDetail, distributeDetail))
            }
            val localPaths = collectDetail.hashes.values.flatMapTo(mutableSetOf()) { it.keys }
            val collectedCount = collectDetail.copied.size

            // 本机删掉的条目要同步成仓库里的删除。否则：collect 只收「本机存在」的文件，
            // 仓库里那份一直留着 → addAndCommit 把它当原样提交 → distribute 又照仓库把它写回本机，
            // 表现为「删了记忆、同步一次又回来」（2026-10-18 实测 mtime 全是同一秒）。
            // basePaths 里没有的不算删除，避免首次同步或换设备时误删。
            // 只在本轮扫过的根下判删除：外置存储未挂载、SAF 授权失效时那几个 root 根本列不出文件，
            // 按 localPaths 求差会把整个 projects/<key>/ 当成「本机删除」，直接删掉仓库那份再推上去。
            val deletedLocally = mutableSetOf<String>()
            for (rel in basePaths) {
                if (rel in localPaths || isSoulFile(rel)) continue
                val sources = roots.filter { rel.startsWith("${it.repoPrefix}/") }
                if (sources.isEmpty() || !collectDetail.scannedRoots.containsAll(sources)) continue
                try {
                    val stillAbsent = sources.all { root ->
                        val source = files.checked(root.dir, rel.removePrefix("${root.repoPrefix}/"))
                        Files.isDirectory(root.dir.toPath(), NOFOLLOW_LINKS) && Files.notExists(source.toPath(), NOFOLLOW_LINKS)
                    }
                    if (!stillAbsent) continue
                    Files.delete(files.checked(repoDir, rel).toPath())
                    deletedLocally += rel
                    locallyModified += rel
                } catch (e: Exception) {
                    val failure = "$rel：${e.message ?: e.javaClass.simpleName}"
                    collectDetail = collectDetail.copy(failed = listOf(failure))
                    return@withContext finish(outcomeOf(false, "记忆删除同步失败：$failure", collectDetail, distributeDetail))
                }
            }

            ensureRepo()
            ensureRemote(url)
            addAndCommit()

            // 远端分支在不在、有没有新提交，先问一次，别拿「拉不到」当「没有」。
            val remoteRef = gitData("git ls-remote --heads origin ${quote("refs/heads/$branch")}", "无法访问远端仓库") { data ->
                data.bufferedReader().useLines { lines ->
                    val line = lines.firstOrNull() ?: return@useLines null
                    val ref = line.substringBefore('\t')
                    if (ref.isBlank() || line.substringAfter('\t', "") != "refs/heads/$branch") {
                        throw IOException("远端分支记录不完整")
                    }
                    ref
                }
            }

            var remotePaths: Set<String> = emptySet()
            if (remoteRef != null) {
                val fetch = run("git fetch --quiet origin ${quote(branch)}")
                if (fetch.exitCode != 0) {
                    val reason = fetch.output.trim().takeLast(400).ifBlank { "git 退出码 ${fetch.exitCode}" }
                    return@withContext finish(outcomeOf(false, "拉取远端失败：$reason", collectDetail, distributeDetail))
                }
                remotePaths = readRemotePaths(remoteRef)
                // 把本地提交重放到远端最新提交之上：rebase 的三方基正是「上次与远端共享的提交」，
                // 即需求里的 base。本机改 / 远端改 / 两侧都改由 git 判定，两侧都改则下面逐条保留双方。
                val rebase = run(
                    "git -c user.name=$GIT_AUTHOR_NAME -c user.email=$GIT_AUTHOR_EMAIL rebase ${quote(remoteRef)}"
                )
                if (rebase.exitCode != 0) {
                    if (!rebaseInProgress(repoDir) || rebase.exitCode == null) {
                        if (rebaseInProgress(repoDir)) run("git rebase --abort")
                        // 不是冲突能解释的失败（无共同祖先、工作树不干净、网络等）：干净中止并回报。
                        val reason = rebase.output.trim().takeLast(400).ifBlank { "git 退出码 ${rebase.exitCode}" }
                        return@withContext finish(outcomeOf(false, "拉取失败：$reason", collectDetail, distributeDetail))
                    }
                    val resolution = resolveRebaseConflicts(repoDir, locallyModified, collectDetail)
                    conflicts = resolution.conflicts
                    archivedRemote = resolution.archivedRemote
                    val failure = resolution.failure
                    if (failure != null) {
                        return@withContext finish(outcomeOf(false, failure, collectDetail, distributeDetail, conflicts))
                    }
                }
            }

            // 冲突归档与 rebase 结束后的收尾是在上一步之后写进工作树的，单独补一次提交。
            addAndCommit()
            distributeDetail = distribute(repoDir, locallyModified, collectDetail)
            if (distributeDetail.failed.isNotEmpty()) {
                val message = "记忆补回失败：${distributeDetail.failed.first()}"
                return@withContext finish(outcomeOf(false, message, collectDetail, distributeDetail, conflicts))
            }
            val restored = distributeDetail.restored
            val push = run("git push -u origin ${quote(branch)}")
            if (push.exitCode != 0) {
                val reason = push.output.trim().takeLast(400).ifBlank { "git 退出码 ${push.exitCode}" }
                val restoredHint = if (restored > 0) "（已先从远端补回本机 $restored 个文件）" else ""
                return@withContext finish(outcomeOf(false, "推送失败$restoredHint：$reason", collectDetail, distributeDetail, conflicts))
            }
            // 删除判定：本机主动删掉的条目已在 collect 之后从仓库移除（见 deletedLocally），不应报疑似他端删除；
            // 真正疑似在别的设备被删掉的是「base 有、所属 root 已完成扫描、本机仍在且未改动，但远端已不存在」的条目。
            val pending = if (remoteRef != null) {
                basePaths.asSequence()
                    .filter { rel ->
                        rel in localPaths &&
                            rel !in locallyModified &&
                            rel !in remotePaths &&
                            !isSoulFile(rel) &&
                            roots.any { it in collectDetail.scannedRoots && rel.startsWith("${it.repoPrefix}/") }
                    }
                    .sorted()
                    .toList()
            } else {
                emptyList()
            }
            val message = successMessage(collectedCount, restored, conflicts, archivedRemote, pending.size)
            finish(outcomeOf(true, message, collectDetail, distributeDetail, conflicts, pending))
        } catch (e: Exception) {
            FileLogger.w(TAG, "记忆同步失败: ${e.message}", e)
            val reason = e.message.orEmpty().take(400).ifBlank { "同步失败" }
            finish(outcomeOf(false, reason, collectDetail, distributeDetail, conflicts))
        }
    }

    /**
     * 把收集/补回明细一并带进结果：失败分支同样要能说出「收到了哪些、哪里写失败」。
     * 集中一处构造，免得新增明细字段时哪个分支漏了。
     */
    private fun outcomeOf(
        success: Boolean,
        message: String,
        collectDetail: CollectDetail,
        distributeDetail: DistributeDetail,
        conflicts: Int = 0,
        pending: List<String> = emptyList(),
    ): MemorySyncOutcome = MemorySyncOutcome(
        success = success && collectDetail.failed.isEmpty() && distributeDetail.failed.isEmpty(),
        message = message,
        collected = collectDetail.copied.size,
        conflicts = conflicts,
        pendingDeletions = pending,
        collectedFiles = collectDetail.copied,
        unchangedSkipped = collectDetail.unchanged,
        localKept = distributeDetail.localKept,
        failedWrites = collectDetail.failed + distributeDetail.failed,
    )

    /** 统一收尾：把结果落到设置里（供界面回显），成功才更新 lastSyncAt。 */
    private fun finish(outcome: MemorySyncOutcome): MemorySyncOutcome {
        settings.lastResult = outcome.message
        settings.lastPendingDeletions = outcome.pendingDeletions.joinToString("\n")
        if (outcome.success && outcome.failedWrites.isEmpty()) settings.lastSyncAt = System.currentTimeMillis()
        return outcome
    }

    /** 给用户看的那句话：把收集数、补回数、冲突数、疑似删除数都摊开。 */
    private fun successMessage(collected: Int, restored: Int, conflicts: Int, archivedRemote: Int, pendingDeletions: Int): String {
        val parts = mutableListOf("收上 $collected 个文件")
        if (restored > 0) parts += "补回本机 $restored 个文件"
        if (conflicts > 0) parts += "冲突 $conflicts 条待确认"
        if (archivedRemote > 0) parts += "其中 $archivedRemote 条保留本机版本，远端版本已存进 archive/"
        if (conflicts > archivedRemote) parts += "单边冲突 ${conflicts - archivedRemote} 条，保留仍存在的版本"
        if (pendingDeletions > 0) parts += "疑似被其他设备删除 $pendingDeletions 条"
        return "已同步到记忆仓库（${parts.joinToString("，")}）"
    }

    /**
     * A 时代的布局是「仓库根就是全局记忆目录」（散件摊在根下）。改成收集桶后，
     * 把根下不属于 `global/` / `projects/` 的东西一次性归进 `global/`，免得它们永远赖在根上。
     */
    private fun migrateLegacyLayout(repoDir: File) {
        val keep = setOf(GLOBAL_DIR, PROJECTS_DIR, ".git", ".gitignore")
        val globalDir = File(repoDir, GLOBAL_DIR).apply { mkdirs() }
        repoDir.listFiles()?.filter { it.name !in keep }?.forEach { item ->
            val target = File(globalDir, item.name)
            if (!target.exists()) runCatching { item.renameTo(target) }
        }
    }

    /** 把本机统计与临时文件挡在仓库外：它们跟着设备走，进仓库只会互相覆盖。 */
    private fun writeGitIgnore(repoDir: File) {
        val file = File(repoDir, ".gitignore")
        val expected = ".memory-usage.json\n*.tmp\n"
        if (files.read(file)?.bytes?.toString(Charsets.UTF_8) != expected) {
            files.atomicWrite(file, expected.toByteArray())
        }
    }

    /**
     * 收集：把各来源的记忆拷进仓库工作树。
     *
     * 只覆盖内容不同的同名文件、不清理仓库里已有的内容——别的设备推上来的项目目录得留着。
     * 每个根单独保留采集时的哈希。根目录原本不存在时允许补回，但不从空集推断删除。
     */
    private fun collect(
        repoDir: File,
        roots: List<LocalRoot>,
        locallyModified: MutableSet<String>,
    ): CollectDetail {
        val copied = mutableListOf<String>()
        var unchanged = 0
        val failed = mutableListOf<String>()
        val hashes = mutableMapOf<LocalRoot, Map<String, String>>()
        val scannedRoots = mutableSetOf<LocalRoot>()
        for (root in roots) {
            val snapshot = mutableMapOf<String, String>()
            var path = root.repoPrefix
            try {
                val scanned = walkFiles(root.dir) { src, relWithin ->
                    if (isSoulFile(relWithin)) return@walkFiles
                    val rel = "${root.repoPrefix}/$relWithin"
                    path = rel
                    val sourceHash = files.fingerprint(src) ?: throw IOException("file_changed")
                    snapshot[rel] = sourceHash
                    val target = files.checked(repoDir, rel)
                    if (files.fingerprint(target) == sourceHash) {
                        unchanged++
                    } else {
                        locallyModified += rel
                        files.atomicCopy(src, target, sourceHash)
                        copied += rel
                    }
                    path = root.repoPrefix
                }
                hashes[root] = snapshot
                if (scanned) scannedRoots += root
            } catch (e: Exception) {
                failed += "$path：${e.message ?: e.javaClass.simpleName}"
                FileLogger.w(TAG, "收集失败: $path", e)
                break
            }
        }
        if (failed.isEmpty()) FileLogger.i(TAG, "收集完成：${copied.size} 个文件（内容未变跳过 $unchanged 个）")
        return CollectDetail(copied, unchanged, failed, hashes, scannedRoots)
    }

    /**
     * 分发：把仓库里的最新内容带回本机，返回补回明细。
     *
     * 只动**本机没改过**的条目（[locallyModified] 之外）：本机改过的一律保留，冲突条目也在其中。
     * 于是「远端改了、本机没改」会更新本机；「双方都改」保持本机不变（远端版本已在 archive/）。
     */
    private fun distribute(repoDir: File, locallyModified: Set<String>, collected: CollectDetail): DistributeDetail {
        var restored = 0
        var localKept = 0
        val failed = mutableListOf<String>()
        for ((root, snapshot) in collected.hashes) {
            var path = root.repoPrefix
            try {
                walkFiles(File(repoDir, root.repoPrefix)) { repoFile, relWithin ->
                    if (isSoulFile(relWithin)) return@walkFiles
                    val rel = "${root.repoPrefix}/$relWithin"
                    if (rel in locallyModified) {
                        localKept++
                        return@walkFiles
                    }
                    path = rel
                    val target = files.checked(root.dir, relWithin)
                    when (files.copyIfUnchanged(target, snapshot[rel], repoFile)) {
                        MemorySyncFiles.Publication.KEPT -> localKept++
                        MemorySyncFiles.Publication.WRITTEN -> restored++
                        MemorySyncFiles.Publication.UNCHANGED -> Unit
                    }
                    path = root.repoPrefix
                }
            } catch (e: Exception) {
                failed += "$path：${e.message ?: e.javaClass.simpleName}"
                FileLogger.w(TAG, "补回失败: $path", e)
                break
            }
        }
        return DistributeDetail(restored, localKept, failed)
    }

    /** collect 的明细：[copied] 实际写盘的文件（仓库相对路径），[unchanged] 内容未变跳过数，[failed] 写盘失败项。 */
    private data class CollectDetail(
        val copied: List<String> = emptyList(),
        val unchanged: Int = 0,
        val failed: List<String> = emptyList(),
        val hashes: Map<LocalRoot, Map<String, String>> = emptyMap(),
        val scannedRoots: Set<LocalRoot> = emptySet(),
    )

    /** distribute 的明细：[restored] 补回本机的条目数，[localKept] 本机改过而保留本机版本数，[failed] 补回失败项。 */
    private data class DistributeDetail(
        val restored: Int = 0,
        val localKept: Int = 0,
        val failed: List<String> = emptyList(),
    )

    /**
     * 处理 rebase 冲突：**保留本机版本、把远端版本另存进该条目的 `archive/`**，直到 rebase 结束。
     *
     * rebase 冲突里 `--ours` 是被 rebase 到的上游（远端）、`--theirs` 是正在重放的本地提交，
     * 所以保留本机用 `--theirs`，远端版本从索引 stage 2（`<rev>:2:<path>`）取。
     * 两侧都标待确认：只归档不标，远端改动就会被静默埋进 archive/，用户永远看不到冲突发生过。
     * 全部冲突处理完仍收不了尾则 `rebase --abort` 干净中止，绝不把工作树留在中间态。
     */
    private suspend fun resolveRebaseConflicts(
        repoDir: File,
        locallyModified: MutableSet<String>,
        collected: CollectDetail,
    ): RebaseResolution {
        var conflicts = 0
        var archivedRemote = 0
        var rounds = 0
        while (rebaseInProgress(repoDir) && rounds++ < MAX_REBASE_ROUNDS) {
            try {
                val stages = conflictStages()
                if (stages.isEmpty()) throw IOException("缺少冲突索引记录")
                for ((path, sides) in stages) {
                    val localPresent = 3 in sides
                    if (!localPresent && 2 !in sides) throw IOException("缺少本机冲突版本")
                    val archived = if (localPresent && 2 in sides) archiveRemoteVersion(repoDir, path) else null
                    val side = if (localPresent) "--theirs" else "--ours"
                    val checkout = run("git --literal-pathspecs checkout $side -- ${quote(path)}")
                    if (checkout.exitCode != 0) throw IOException("冲突处理失败")
                    if (localPresent) {
                        markConflictPending(repoDir, path, archived, collected)
                    } else {
                        // 本机删除时只剩远端版本；不能标成本机生效，补回也必须遵守采集时的空快照。
                        markPending(files.checked(repoDir, path), MemoryConflictSide.REMOTE)
                    }
                    if (run("git --literal-pathspecs add -- ${quote(path)}").exitCode != 0) throw IOException("冲突暂存失败")
                    if (localPresent) locallyModified += path else locallyModified -= path
                    conflicts++
                    if (archived != null) archivedRemote++
                }
                val next = run(
                    "GIT_EDITOR=true git -c user.name=$GIT_AUTHOR_NAME -c user.email=$GIT_AUTHOR_EMAIL rebase --continue"
                )
                if (next.exitCode == null || (next.exitCode != 0 && !rebaseInProgress(repoDir))) {
                    throw IOException("继续变基失败")
                }
            } catch (e: IOException) {
                if (rebaseInProgress(repoDir)) run("git rebase --abort")
                return RebaseResolution(conflicts, archivedRemote, "冲突处理失败：${e.message}")
            }
        }
        if (rebaseInProgress(repoDir)) {
            run("git rebase --abort")
            return RebaseResolution(conflicts, archivedRemote, "拉取冲突无法自动处理，已中止（本机改动未动，可稍后重试）")
        }
        return RebaseResolution(conflicts, archivedRemote, null)
    }

    private suspend fun archiveRemoteVersion(repoDir: File, path: String): String {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val archiveRel = if (dir.isEmpty()) {
            "$ARCHIVE_DIR/$REMOTE_ARCHIVE_PREFIX$name"
        } else {
            "$dir/$ARCHIVE_DIR/$REMOTE_ARCHIVE_PREFIX$name"
        }
        gitData("git cat-file blob ${quote(":2:$path")}", "远端版本不完整") { data ->
            val hash = files.fingerprint(data) ?: throw IOException("远端版本不完整")
            files.atomicCopy(data, files.checked(repoDir, archiveRel), hash)
        }
        return archiveRel
    }

    /** 一条冲突的双方都标待确认；本机那份在仓库工作树与本机记忆目录里各标一次。 */
    private fun markConflictPending(repoDir: File, path: String, archived: String?, collected: CollectDetail) {
        markPending(File(repoDir, path), MemoryConflictSide.LOCAL)
        // 仓库副本会被下次 collect 用本机文件覆盖，所以本机原件也得标，否则标记下一轮就丢了。
        for ((root, snapshot) in collected.hashes) {
            val expected = snapshot[path] ?: continue
            val target = files.checked(root.dir, path.removePrefix("${root.repoPrefix}/"))
            markPending(target, MemoryConflictSide.LOCAL, expected)
        }
        // 归档那份要标成对侧：它不参与生效，别在清单里被当成「本机正在用的约定」。
        archived?.let { markPending(File(repoDir, it), MemoryConflictSide.REMOTE) }
    }

    /**
     * 给一条记忆打待确认：frontmatter 补 `pending: true`，description 追加冲突说明。
     *
     * 已有待确认条目只纠正反向同步标记；普通待确认不能被误标为本机生效。
     * [side] 同时决定说明文案与它代表的那一侧，文案由 [MemoryConflictSide] 统一给出，
     * 渲染端按同一份文案把这一侧认回来。
     */
    private fun markPending(file: File, side: MemoryConflictSide, expectedLocal: String? = null) {
        val current = files.read(file) ?: return
        if (expectedLocal != null && current.hash != expectedLocal) return
        val text = current.bytes.toString(Charsets.UTF_8)
        val normalized = text.replace("\r\n", "\n")
        val headEnd = if (normalized.startsWith("---\n")) normalized.indexOf("\n---", startIndex = 4) else -1
        val head = if (headEnd >= 0) normalized.substring(4, headEnd) else ""
        val lines = if (head.isEmpty()) mutableListOf<String>() else head.split("\n").toMutableList()
        val descIndex = lines.indexOfFirst { it.trimStart().startsWith("description:") }
        val description = lines.getOrNull(descIndex).orEmpty().trimEnd(' ', '\'', '"')
        val previous = MemoryConflictSide.trailingMarker.find(description)?.value
        if (previous != null) {
            val oldSide = MemoryConflictSide.fromDescription(previous) ?: return
            if (oldSide == side && PENDING_LINE.containsMatchIn(head)) return
            lines[descIndex] = lines[descIndex].replace(previous, previous.replace(oldSide.markerSuffix, side.markerSuffix))
        } else {
            if (PENDING_LINE.containsMatchIn(head)) return
            val marker = side.marker(SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date()))
            if (descIndex >= 0) lines[descIndex] = appendMarkerToLine(lines[descIndex], marker)
            else lines.add("description: \"$marker\"")
        }
        lines.removeAll { it.startsWith("pending:") }
        lines.add("pending: true")
        val body = if (headEnd >= 0) normalized.substring(headEnd) else "\n---\n$normalized"
        val bytes = "---\n${lines.joinToString("\n")}$body".toByteArray()
        if (expectedLocal == null) files.atomicWrite(file, bytes)
        else files.publishIfUnchanged(file, expectedLocal, MemorySyncFile(bytes, MemorySyncFiles.hash(bytes)))
    }

    /** 把标记塞进 description 值：有引号就塞在收尾引号前，没有就整体包成双引号标量。 */
    private fun appendMarkerToLine(line: String, marker: String): String {
        val colon = line.indexOf(':')
        if (colon < 0) return line
        val prefix = line.substring(0, colon + 1)
        val raw = line.substring(colon + 1).trim()
        val value = when {
            raw.length >= 2 && raw.first() == '"' && raw.last() == '"' -> raw.dropLast(1) + " $marker\""
            raw.length >= 2 && raw.first() == '\'' && raw.last() == '\'' -> raw.dropLast(1) + " $marker'"
            raw.isEmpty() -> "\"$marker\""
            else -> "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + " $marker\""
        }
        return "$prefix $value"
    }

    /** 上一次异常中断留下的 rebase / merge 中间态，开工前先收干净。 */
    private suspend fun abortInterruptedState(repoDir: File) {
        if (!File(repoDir, ".git").isDirectory) return
        if (rebaseInProgress(repoDir)) run("git rebase --abort")
        if (File(File(repoDir, ".git"), "MERGE_HEAD").isFile) run("git merge --abort")
    }

    private fun rebaseInProgress(repoDir: File): Boolean {
        val gitDir = File(repoDir, ".git")
        return File(gitDir, "rebase-merge").exists() || File(gitDir, "rebase-apply").exists()
    }

    // 索引能区分远端删除和读取失败。路径可含换行，使用 Git 的 NUL 分隔格式。
    private suspend fun conflictStages(): Map<String, Set<Int>> =
        gitData("git ls-files --unmerged -z", "读取冲突索引失败") { data ->
            val result = linkedMapOf<String, MutableSet<Int>>()
            forEachRecord(data) { record ->
                val stage = record.substringBefore('\t').substringAfterLast(' ').toIntOrNull()
                val path = record.substringAfter('\t', "")
                if (stage == null || stage !in 1..3 || path.isEmpty()) throw IOException("冲突索引不完整")
                result.getOrPut(path) { mutableSetOf() }.add(stage)
            }
            result
        }

    private suspend fun readRemotePaths(ref: String): Set<String> =
        gitData("git ls-tree -r -z --name-only ${quote(ref)}", "读取远端记忆目录失败") { data ->
            val result = mutableSetOf<String>()
            forEachRecord(data) { path ->
                if (path.startsWith("$GLOBAL_DIR/") || path.startsWith("$PROJECTS_DIR/")) result.add(path)
            }
            result
        }

    private fun forEachRecord(data: File, accept: (String) -> Unit) {
        data.bufferedReader().use { input ->
            val record = StringBuilder()
            while (true) {
                val ch = input.read()
                if (ch == -1) break
                if (ch != 0) record.append(ch.toChar()) else {
                    if (record.isEmpty()) throw IOException("Git 路径记录为空")
                    accept(record.toString())
                    record.setLength(0)
                }
            }
            if (record.isNotEmpty()) throw IOException("Git 路径记录不完整")
        }
    }

    // 命令返回文本会合并 stderr、截断长行并追加排队说明。原始数据单独落到工作树外，避免 git add 收进去。
    private suspend fun <T> gitData(command: String, failure: String, read: (File) -> T): T {
        val dir = files.directory(containerInstaller.aharouDir)
        val data = Files.createTempFile(dir.toPath(), ".memory-git-", ".tmp").toFile()
        try {
            val result = run("$command > ${quote("/root/.aharou/${data.name}")}")
            if (result.exitCode != 0 || result.outputTruncated) {
                val reason = when {
                    result.exitCode == null -> "命令超时或未正常结束"
                    result.outputTruncated -> "命令输出不完整"
                    else -> "git 退出码 ${result.exitCode}"
                }
                throw IOException("$failure：$reason")
            }
            return read(files.checked(data))
        } finally {
            Files.deleteIfExists(data.toPath())
        }
    }

    /** 参与同步的本地根：仓库前缀 ↔ 本机落盘目录。global 一处、每个可用工作区一处、每个远程 key 一处。 */
    private data class LocalRoot(val repoPrefix: String, val dir: File)

    private fun localRoots(): List<LocalRoot> {
        val roots = mutableListOf(LocalRoot(GLOBAL_DIR, memoryStore.dir))
        workspaceRepository.workspaces.value
            .filter { it.available }
            .forEach { ws ->
                roots += LocalRoot("$PROJECTS_DIR/${projectKey(ws)}", File(File(ws.path, ".aharou"), "memory"))
            }
        val remote = remoteProjectsRoot()
        if (remote != null) {
            val children = remote.listFiles() ?: throw IOException("unreadable_directory: $PROJECTS_DIR")
            children.filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }.forEach { keyDir ->
                roots += LocalRoot("$PROJECTS_DIR/$REMOTE_PREFIX${keyDir.name}", keyDir)
            }
        }
        return roots
    }

    private fun repoPathsUnder(repoDir: File, prefix: String): Set<String> {
        val out = mutableSetOf<String>()
        walkFiles(File(repoDir, prefix)) { _, relWithin -> out += "$prefix/$relWithin" }
        return out
    }

    /** 递归遍历目录下的文件；符号链接一律跳过（详见 [walkInto]）。 */
    private fun walkFiles(root: File, onFile: (File, String) -> Unit): Boolean {
        files.checked(root)
        if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return false
        walkInto(root, "", onFile)
        return true
    }

    private fun walkInto(dir: File, prefix: String, onFile: (File, String) -> Unit) {
        val children = dir.listFiles() ?: throw IOException("unreadable_directory: ${prefix.ifEmpty { dir.name }}")
        children.forEach { child ->
            // 跳过符号链接（判断源侧）：循环链接会无限递归，指向目录外的链接会把不该同步的文件收进仓库。
            if (isIgnored(child.name) || Files.isSymbolicLink(child.toPath())) return@forEach
            val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            when {
                Files.isDirectory(child.toPath(), NOFOLLOW_LINKS) -> walkInto(child, rel, onFile)
                Files.isRegularFile(child.toPath(), NOFOLLOW_LINKS) -> onFile(child, rel)
                else -> throw IOException("unreadable_entry: $rel")
            }
        }
    }

    /** 不跟着记忆走的东西：仓库自身的元数据、设备本地统计、临时文件。 */
    private fun isIgnored(name: String): Boolean =
        name == ".git" || name == ".gitignore" || name == ".memory-usage.json" || name.endsWith(".tmp")

    private suspend fun ensureRepo() {
        if (run("git rev-parse --is-inside-work-tree").exitCode == 0) return
        val init = run("git init -b main")
        if (init.exitCode != 0) {
            throw IllegalStateException("初始化仓库失败：${init.output.trim().take(200)}")
        }
    }

    private suspend fun ensureRemote(url: String) {
        val current = run("git remote get-url origin")
        if (current.exitCode == 0) {
            if (current.output.trim() != url.trim()) run("git remote set-url origin ${quote(url)}")
        } else {
            run("git remote add origin ${quote(url)}")
        }
        // 仓库级配置而非全局：只让这一个仓库拿到凭据，不扩散到容器里的其它目录。
        run("git config --local credential.helper ${quote(CREDENTIAL_HELPER)}")
    }

    private suspend fun addAndCommit() {
        val add = run("git add -A")
        if (add.exitCode != 0) throw IllegalStateException("暂存失败：${add.output.trim().take(200)}")
        val diff = run("git diff --cached --quiet --exit-code")
        when (diff.exitCode) {
            0 -> return
            1 -> Unit
            else -> throw IllegalStateException("检查暂存区失败：${diff.output.trim().take(200)}")
        }
        // 用 -c 传署名而不是写进仓库配置：这个仓库是用户的，别留下我们的痕迹。
        val commit = run("git -c user.name=$GIT_AUTHOR_NAME -c user.email=$GIT_AUTHOR_EMAIL commit -m ${quote("memory: ${timestamp()}")}")
        if (commit.exitCode != 0) throw IllegalStateException("提交失败：${commit.output.trim().take(200)}")
    }

    /** 仓库工作树（宿主路径）。 */
    private fun repoDir(): File = File(containerInstaller.aharouDir, "memory-repo")

    /** 远程工作区的项目记忆根：`<aharou>/memory/projects`。 */
    private fun remoteProjectsRoot(): File? =
        File(File(containerInstaller.aharouDir, "memory"), "projects").takeIf { it.isDirectory }

    /**
     * 项目目录名：`<工作区名>-<项目身份短哈希>`。
     *
     * 身份优先取该项目自己的 git remote 地址，没 git 的工作区退回用工作区名。
     * **不能用工作区路径**：路径是「这个项目在这台设备上放哪儿」，换台设备就变了，
     * 同一个项目会被当成两个目录，跨设备同步回来的项目记忆也就归不了位。
     */
    private fun projectKey(ws: Workspace): String {
        val identity = gitRemoteOf(ws.path) ?: ws.name
        return "${sanitize(ws.name).take(40)}-${shortHash(identity)}"
    }

    /** 直接读 `.git/config` 的 remote 地址作为项目身份；没有 git 或没配 remote 时返回 null。 */
    private fun gitRemoteOf(workspacePath: String): String? {
        val config = File(File(workspacePath, ".git"), "config")
        if (!config.isFile) return null
        return runCatching {
            config.readLines()
                .map { it.trim() }
                .firstOrNull { it.startsWith("url = ") }
                ?.removePrefix("url = ")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** 目录名安全化：去掉路径分隔符等不进文件名的字符。 */
    private fun sanitize(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "project" }

    private fun shortHash(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(8)

    /** 命令自带 cd，不依赖引擎的路径映射（仓库目录不在工作区映射表里）。 */
    private suspend fun run(command: String): CommandResult = engine.runCommandSyncWithExit(
        "cd ${quote(CONTAINER_REPO_DIR)} && $command", projectPath = null, timeoutMs = TIMEOUT_MS
    )

    /** 单引号包裹并转义内部单引号，保证仓库地址/分支名里的特殊字符不会被 shell 解释。 */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

    /** 一次 rebase 冲突处理的结果：处理了几条，以及是否已干净中止。 */
    private data class RebaseResolution(val conflicts: Int, val archivedRemote: Int, val failure: String?)

    private companion object {
        /** 单条 git 命令的超时：推送要联网，给足时间但仍设上限，避免卡住界面。 */
        const val TIMEOUT_MS = 120_000L
    }
}
