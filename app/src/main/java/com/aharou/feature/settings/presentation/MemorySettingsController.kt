package com.aharou.feature.settings.presentation

import com.aharou.feature.agent.domain.memory.Memory
import com.aharou.feature.agent.domain.memory.MemoryArchiveInfo
import com.aharou.feature.agent.domain.memory.MemoryAutoCompactSettings
import com.aharou.feature.agent.domain.memory.MemoryOrganizeReport
import com.aharou.feature.agent.domain.memory.MemoryTopicOrganizer
import com.aharou.feature.agent.domain.memory.MemoryCompactReport
import com.aharou.feature.agent.domain.memory.MemoryCompactor
import com.aharou.feature.agent.domain.memory.MemoryDistiller
import com.aharou.feature.agent.domain.memory.MemoryRepository
import com.aharou.feature.agent.domain.memory.MemoryScope
import com.aharou.feature.agent.domain.memory.MemoryType
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import javax.inject.Inject
import javax.inject.Singleton
import com.aharou.feature.agent.domain.memory.MemoryWriteResult
import com.aharou.feature.agent.domain.memory.MemoryConflictSide
import com.aharou.feature.agent.domain.memory.MemorySource
import com.aharou.feature.agent.domain.memory.isLocalSideConflict
import com.aharou.feature.agent.domain.memory.MemoryFileStorage
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** 「立即蒸馏」的结果。 */
enum class DistillOutcome { WRITTEN, NOTHING }

/**
 * 记忆写操作（保存 / 删除 / 恢复归档）的失败原因；null = 没有待提示的失败。
 *
 * 给枚举而不是文案：界面文案在 strings.xml，这一层不硬编码中文。
 */
enum class MemoryActionError { NO_WORKSPACE, SAVE_FAILED, DELETE_FAILED, RESTORE_FAILED, STALE }

/** 跨设备冲突时从同目录 `archive/remote-<name>.md` 读出的远端版本预览。 */
internal class RemoteConflictPreview(val memory: Memory) {
    val archiveFileName = requireNotNull(memory.file).name
    val description = memory.description
    val content = memory.content
}

internal enum class MemoryFilter { ALL, PENDING, CONFLICT }

internal fun Memory.conflictNames(): List<String> = if (!pending) emptyList() else keywords
    .filter { it.startsWith("conflict:") }
    .map { it.removePrefix("conflict:").trim() }
    .filter { it.isNotBlank() }
    .distinct()

internal fun Memory.hasConflict(): Boolean = pending && (
    MemoryConflictSide.fromDescription(description) != null || conflictNames().any { !it.equals(name, true) }
)

// 每轮加载独立快照，切换范围后即使同名也不能沿用旧条目的编辑、归档或检索结果。
internal class MemoryPage(
    val scope: MemoryScope,
    val root: String?,
    entries: List<Memory> = emptyList(),
    val archives: List<MemoryArchiveInfo> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
    val archiveFailed: Boolean = false,
) {
    val entries = entries.filter { it.scope == scope }
    val pendingCount = this.entries.count { it.pending }
    val conflictCount = this.entries.count { it.hasConflict() }
    private val byName = this.entries.groupBy { it.name }
    private val modified = this.entries.associate { it.name to (it.file?.lastModified() ?: 0L) }

    fun modifiedAt(memory: Memory): Long = modified[memory.name] ?: 0L

    fun resolve(hit: Memory): Memory? = if (hit.scope != scope) null else
        byName[hit.name]?.singleOrNull()?.takeIf { it.version == hit.version }

    fun counterpart(memory: Memory): Memory? {
        if (memory.scope != scope || MemoryConflictSide.fromDescription(memory.description) != null) return null
        val name = memory.conflictNames().singleOrNull() ?: return null
        if (name.equals(memory.name, ignoreCase = true)) return null
        return byName[name]?.singleOrNull()
    }

    suspend fun search(query: String, filter: MemoryFilter): List<Memory> = withContext(Dispatchers.Default) {
        val term = query.trim()
        if (term.isEmpty() && filter == MemoryFilter.ALL) return@withContext entries
        entries.filter { memory ->
            ensureActive()
            val include = when (filter) {
                MemoryFilter.ALL -> true
                MemoryFilter.PENDING -> memory.pending
                MemoryFilter.CONFLICT -> memory.hasConflict()
            }
            include && (term.isEmpty() || memory.name.contains(term, true) ||
                memory.description.contains(term, true) || memory.keywords.any { it.contains(term, true) } ||
                memory.content.contains(term, true))
        }
    }
}

/**
 * 设置页「记忆」分区的状态与操作。
 *
 * 从 SettingsViewModel 抽出来：那个类逼近单文件行数门禁，而记忆这一块与其它设置项没有耦合。
 * 只在这里做数据读取与判定，界面负责展示与提示文案。
 */
@Singleton
class MemorySettingsController @Inject constructor(
    private val memoryRepository: MemoryRepository,
    private val memoryCompactor: MemoryCompactor,
    private val memoryDistiller: MemoryDistiller,
    private val workspaceRepository: WorkspaceRepository,
    private val autoCompactSettings: MemoryAutoCompactSettings,
    private val topicOrganizer: MemoryTopicOrganizer,
) {
    private val _autoOrganize = MutableStateFlow(autoCompactSettings.autoOrganize)
    val autoOrganize: StateFlow<Boolean> = _autoOrganize.asStateFlow()

    private val _organizeReport = MutableStateFlow(autoCompactSettings.lastOrganizeReport)
    val organizeReport: StateFlow<MemoryOrganizeReport?> = _organizeReport.asStateFlow()

    private val _page = MutableStateFlow(MemoryPage(MemoryScope.GLOBAL, null, loading = true))
    internal val page = _page.asStateFlow()

    private val _actionError = MutableStateFlow<MemoryActionError?>(null)
    val actionError: StateFlow<MemoryActionError?> = _actionError.asStateFlow()

    /** 整理记忆是否在跑，以及本次结果（合并了几条）。 */
    private val _compacting = MutableStateFlow(false)
    val compacting: StateFlow<Boolean> = _compacting.asStateFlow()

    private val _compactResult = MutableStateFlow<MemoryCompactReport?>(null)
    val compactResult: StateFlow<MemoryCompactReport?> = _compactResult.asStateFlow()

    /** 「立即蒸馏」是否正在跑，以及结果提示（消费后清空）。 */
    private val _distilling = MutableStateFlow(false)
    val distilling: StateFlow<Boolean> = _distilling.asStateFlow()

    private val _distillResult = MutableStateFlow<DistillOutcome?>(null)
    val distillResult: StateFlow<DistillOutcome?> = _distillResult.asStateFlow()


    /** 项目记忆所属工作区；null 表示当前没有工作区，项目作用域此时不可浏览。 */
    fun projectRoot(): String? = workspaceRepository.currentPath().takeIf { it.isNotBlank() }

    suspend fun setScope(scope: MemoryScope) {
        if (_page.value.scope != scope) refresh(scope)
    }

    suspend fun refresh(scope: MemoryScope = _page.value.scope) {
        val root = if (scope == MemoryScope.PROJECT) projectRoot() else null
        val request = MemoryPage(scope, root, loading = true)
        _page.value = request
        val loaded = withContext(Dispatchers.IO) {
            if (scope == MemoryScope.PROJECT && root == null) return@withContext MemoryPage(scope, root)
            val entries = runCatching { memoryRepository.listMemories(root, scope) }
            val archives = runCatching { memoryRepository.listArchive(scope, root) }
            MemoryPage(scope, root, entries.getOrDefault(emptyList()), archives.getOrDefault(emptyList()),
                failed = entries.isFailure, archiveFailed = archives.isFailure)
        }
        // 前一次慢读取不能把后一次切区覆盖掉。
        _page.compareAndSet(request, loaded)
    }

    private fun current(page: MemoryPage): Boolean {
        if (page.scope == MemoryScope.PROJECT && page.root == null) {
            _actionError.value = MemoryActionError.NO_WORKSPACE
            return false
        }
        if (page !== _page.value || (page.scope == MemoryScope.PROJECT && page.root != projectRoot())) {
            _actionError.value = MemoryActionError.STALE
            return false
        }
        return true
    }

    /** 界面提示完写失败后调用。 */
    fun consumeActionError() {
        _actionError.value = null
    }

    internal suspend fun save(
        page: MemoryPage,
        name: String,
        description: String,
        content: String,
        type: MemoryType?,
        pending: Boolean?,
        original: Memory?,
    ): Boolean {
        if (!current(page)) return false
        if (original != null && (name != original.name || page.resolve(original) == null)) {
            _actionError.value = MemoryActionError.STALE
            return false
        }
        val result = withContext(Dispatchers.IO) {
            memoryRepository.writeMemory(
                name, description, content, page.scope, page.root, type, pending = pending,
                expectedVersion = if (original == null) MemorySource.VERSION_NEW else original.version.ifBlank { null },
            )
        }
        return finishSave(result)
    }

    private suspend fun finishSave(result: MemoryWriteResult): Boolean {
        _actionError.value = when (result) {
            MemoryWriteResult.Success -> null
            is MemoryWriteResult.VersionConflict -> MemoryActionError.STALE
            is MemoryWriteResult.Failure -> MemoryActionError.SAVE_FAILED
        }
        if (result == MemoryWriteResult.Success) refresh()
        return result == MemoryWriteResult.Success
    }

    internal suspend fun delete(page: MemoryPage, target: Memory): Boolean {
        if (!current(page)) return false
        if (page.resolve(target) == null) {
            _actionError.value = MemoryActionError.STALE
            return false
        }
        val deleted = withContext(Dispatchers.IO) { memoryRepository.deleteMemory(target.name, page.scope, page.root) }
        _actionError.value = if (deleted) null else MemoryActionError.DELETE_FAILED
        if (deleted) refresh()
        return deleted
    }

    internal suspend fun restore(page: MemoryPage, fileName: String): Boolean {
        if (!current(page)) return false
        val restored = withContext(Dispatchers.IO) { memoryRepository.restoreArchive(fileName, page.scope, page.root) }
        _actionError.value = if (restored) null else MemoryActionError.RESTORE_FAILED
        if (restored) refresh()
        return restored
    }

    /** 读取单条归档的原文供界面预览；只读不改状态。 */
    internal suspend fun readArchive(page: MemoryPage, fileName: String): String? {
        if (page.scope == MemoryScope.PROJECT && page.root == null) return null
        return withContext(Dispatchers.IO) {
            runCatching { memoryRepository.readArchive(fileName, page.scope, page.root) }.getOrNull()
        }
    }

    internal suspend fun readRemoteConflict(page: MemoryPage, memory: Memory): RemoteConflictPreview? {
        val local = page.resolve(memory) ?: return null
        if (page.scope == MemoryScope.PROJECT && page.root == null) return null
        return withContext(Dispatchers.IO) {
            runCatching { MemoryFileStorage.readRemoteConflict(local)?.let(::RemoteConflictPreview) }.getOrNull()
        }
    }

    internal suspend fun resolveRemoteConflict(
        page: MemoryPage,
        memory: Memory,
        remote: RemoteConflictPreview?,
        useRemote: Boolean,
    ): Boolean {
        if (!current(page)) return false
        val local = page.resolve(memory)
        if (local == null || local.file != memory.file || !isLocalSideConflict(local)) {
            _actionError.value = MemoryActionError.STALE
            return false
        }
        val result = withContext(Dispatchers.IO) {
            runCatching { MemoryFileStorage.resolveRemoteConflict(local, remote?.memory, useRemote) }
                .getOrElse { MemoryWriteResult.Failure("SAVE_FAILED", it.message.orEmpty()) }
        }
        return finishSave(result)
    }

    /**
     * 整理记忆：把同一主题的重复条目合并成一条。
     * 全局与项目各跑一遍——两个作用域之间不互相改写。
     */
    suspend fun compact() {
        _compacting.value = true
        val projectRoot = projectRoot()
        val report = runCatching {
            val global = memoryCompactor.compact(null, MemoryScope.GLOBAL)
            val project = if (projectRoot != null) {
                memoryCompactor.compact(projectRoot, MemoryScope.PROJECT)
            } else {
                MemoryCompactReport()
            }
            MemoryCompactReport(
                clusters = global.clusters + project.clusters,
                merged = global.merged + project.merged,
                archived = global.archived + project.archived,
                skipped = global.skipped + project.skipped
            )
        }.getOrDefault(MemoryCompactReport())
        _compacting.value = false
        _compactResult.value = report
        // 顺手清理归档：用户点「整理记忆」时也是想把堆积收一收（归档只写不删会一直涨）。
        runCatching { memoryRepository.pruneArchive(MemoryScope.GLOBAL, null) }
        projectRoot?.let { runCatching { memoryRepository.pruneArchive(MemoryScope.PROJECT, it) } }
        refresh()
    }

    fun consumeCompactResult() {
        _compactResult.value = null
    }

    /**
     * 打开时立刻跑一次，不等每日任务：用户刚打开就想看到效果，等一天会以为开关没生效。
     * 只整理全局与当前工作区，其余工作区留给每日任务。
     */
    suspend fun setAutoOrganize(on: Boolean) {
        autoCompactSettings.autoOrganize = on
        _autoOrganize.value = on
        if (!on) return
        withContext(Dispatchers.IO) {
            runCatching { topicOrganizer.organizeIfDue(listOfNotNull(projectRoot()), force = true) }
        }
        _organizeReport.value = autoCompactSettings.lastOrganizeReport
        refresh()
    }

    /** 设置页回到前台时重读：后台每日任务或配置通道可能已经改过。 */
    fun reloadAutoOrganize() {
        _autoOrganize.value = autoCompactSettings.autoOrganize
        _organizeReport.value = autoCompactSettings.lastOrganizeReport
    }

    /**
     * 手动跑一次记忆蒸馏，忽略 7 天间隔。
     *
     * 全程不抛异常：蒸馏失败不应该让设置页崩，失败与「没有新内容」都归于同一提示。
     */
    suspend fun distillNow() {
        _distilling.value = true
        val wrote = runCatching { memoryDistiller.distillIfDue(force = true) }.getOrDefault(false)
        _distilling.value = false
        _distillResult.value = if (wrote) DistillOutcome.WRITTEN else DistillOutcome.NOTHING
    }

    fun consumeDistillResult() {
        _distillResult.value = null
    }
}
