package com.aharou.feature.agent.domain.permission

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.core.util.readConfigOrNull
import com.aharou.core.util.writeTextSafely
import com.aharou.core.watch.FileChangeBatch
import com.aharou.core.watch.FileChangeHub
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工具授权规则的持久化。全局规则存 app 私有目录 (`filesDir/aicode/permissions.json`)，
 * 项目级规则存工作区目录 (`.aicode/permissions.json`)，方便团队通过 git 共享。
 *
 * 文件格式为紧凑的 `Tool(pattern)` 风格，示例：
 * ```json
 * {
 *   "permissions": {
 *     "allow": ["Bash(git pull)", "writeFile"],
 *     "deny": ["Bash(rm -rf /)"],
 *     "gate": ["Bash(gradlew)"]
 *   }
 * }
 * ```
 *
 * `gate` 是门阀：命中即逐次弹窗确认、不可记忆，「始终允许」也盖不住它。
 * 判定口径是「参数里包含该模式」（对 shell 命令即命令文本包含），不是前缀匹配。
 *
 * 安全要点：全局规则存在 app 私有目录，AI 无法篡改；项目级规则存在工作区内，
 * 可被 AI 修改，但作为项目级声明式配置这是有意为之（可 git 追踪/回滚）。
 *
 * 并发模式参考 [McpConfigRepository]：Mutex 保护文件 IO + MutableStateFlow 缓存。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class PermissionRulesRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val workspaceRepository: WorkspaceRepository,
    private val projectAicodeRoot: ProjectAharouRoot,
    private val fileChangeHub: FileChangeHub
) {
    private companion object {
        const val TAG = "PermissionRules"
        const val PERMISSIONS_FILE = "permissions.json"
        /** 项目级配置目录名，容器内即 `~/workspace/.aicode`。 */
        const val AHAROU_DIR_NAME = ".aharou"

        /**
         * 尚未写过 permissions.json 时生效的默认门阀：编译必须逐次确认。
         * 一旦用户建了该文件，规则就完全以文件为准（包括把门阀删光）。
         */
        val DEFAULT_RULES = listOf(
            PermissionRule("Bash", "gradlew", PermissionDecision.GATE)
        )
        val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    }

    /** 全局权限文件：`filesDir/aicode/permissions.json`，与 mcp.json 同级。 */
    private val globalFile: File
        get() = File(File(context.filesDir, "aharou"), PERMISSIONS_FILE)

    /** 当前工作区的项目级权限文件：`workspacePath/.aicode/permissions.json`。 */
    private fun projectFileForPath(workspacePath: String): File =
        File(projectAicodeRoot.forPath(workspacePath), PERMISSIONS_FILE)

    // ── 内存缓存与响应式流 ──────────────────────────────────────

    private val globalState = MutableStateFlow<List<PermissionRule>?>(null)
    private val projectStates = ConcurrentHashMap<String, MutableStateFlow<List<PermissionRule>?>>()
    private val mutex = Mutex()

    // ── 外部修改监听：容器内/手工直接编辑 permissions.json 后刷新缓存，UI 与评估即时生效 ──

    private val watchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 启动配置文件监听：外部修改后按磁盘现状刷新缓存。App 启动调用一次（幂等）。
     * 订阅驱动：[FileChangeHub] 监听两个权限文件所在目录并合并成批上报，不再自建轮询。
     * 保持常驻订阅是因为 AI 权限评估随时要读到最新规则（不像纯 UI 列表可以暂停刷新）。
     */
    fun startWatching() {
        // 权限决策审计（JSONL）与本仓储同域，借此处一次初始化落盘目录（幂等；依赖 App 已 FileLogger.init）。
        DecisionAuditLog.init(context)
        watchScope.launch {
            merge(
                fileChangeHub.watchAicode(),
                fileChangeHub.watchWorkspace("${FileChangeHub.CONTAINER_ROOT}/$AHAROU_DIR_NAME")
            ).collect { batch -> refreshFromDisk(batch) }
        }
    }

    /** 只处理命中的文件；内容确实变化才更新缓存（touch 不算）。 */
    private suspend fun refreshFromDisk(batch: FileChangeBatch) = mutex.withLock {
        val globalPath = globalFile.absolutePath
        if (batch.changes.any { it.hostPath == globalPath }) {
            val rules = loadFromFile(globalFile, globalState.value)
            if (rules != globalState.value) {
                globalState.value = rules
                FileLogger.i(TAG, "检测到全局权限配置变化，已刷新")
            }
        }
        val path = workspaceRepository.currentPath()
        if (batch.changes.any { it.hostPath == projectFileForPath(path).absolutePath }) {
            val state = getProjectState(path)
            // 缓存尚未加载时不处理：首次加载由 [ensureProjectLoaded] 完成，工作区切换不算外部变更。
            if (state.value != null) {
                val rules = loadFromFile(projectFileForPath(path), state.value)
                if (rules != state.value) {
                    state.value = rules
                    FileLogger.i(TAG, "检测到项目权限配置变化，已刷新")
                }
            }
        }
    }

    private fun getProjectState(workspacePath: String): MutableStateFlow<List<PermissionRule>?> =
        projectStates.getOrPut(workspacePath) { MutableStateFlow(null) }

    // ── 懒加载 ──────────────────────────────────────────────────

    private suspend fun ensureGlobalLoaded() {
        if (globalState.value != null) return
        mutex.withLock {
            if (globalState.value != null) return
            globalState.value = loadFromFile(globalFile)
        }
    }

    private suspend fun ensureProjectLoaded(workspacePath: String) {
        val state = getProjectState(workspacePath)
        if (state.value != null) return
        mutex.withLock {
            if (state.value != null) return
            state.value = loadFromFile(projectFileForPath(workspacePath))
        }
    }

    private fun readRules(file: File): List<PermissionRule>? =
        file.readConfigOrNull(TAG, { DEFAULT_RULES }) { raw ->
            val root = JSON.parseToJsonElement(raw).jsonObject
            require(root.isEmpty() || "permissions" in root)
            val section = root["permissions"]?.jsonObject
            require(section.isNullOrEmpty() || section.keys.any { it == "allow" || it == "deny" || it == "gate" })
            JSON.decodeFromJsonElement<PermissionFile>(root).toRuleList().filterNot { it.isExpired() }
        }

    private suspend fun loadFromFile(file: File, previous: List<PermissionRule>? = null): List<PermissionRule> =
        withContext(Dispatchers.IO) {
            readRules(file) ?: previous?.filterNot { it.isExpired() } ?: DEFAULT_RULES
        }

    private fun save(
        file: File,
        state: MutableStateFlow<List<PermissionRule>?>,
        rules: List<PermissionRule>
    ): Boolean {
        val content = rules.toPermissionFile()
        if (!file.writeTextSafely(JSON.encodeToString(PermissionFile.serializer(), content), TAG)) return false
        // config 通道以列表下标定位条目，内存顺序必须与下次从磁盘读取的分组顺序一致。
        state.value = content.toRuleList()
        return true
    }

    // ── 公共 API ────────────────────────────────────────────────

    /** 当前选中的项目名；无选中时为 null（此时项目级规则不可用，仅全局生效）。 */
    fun currentProjectName(): String? = workspaceRepository.current.value?.name

    /** 当前项目名流，跟随工作区切换自动更新，供 UI 订阅。 */
    val currentProjectNameFlow: Flow<String?> = workspaceRepository.current.map { it?.name }

    /**
     * 当前项目规则流：跟随 [workspaceRepository.current] 切换自动重新加载对应项目规则；
     * 无选中工作区时发空列表。供 UI 订阅，避免一次性快照在初始化未完成时读到 null。
     */
    val currentProjectRulesFlow: Flow<List<PermissionRule>> =
        workspaceRepository.current.flatMapLatest { ws ->
            if (ws == null) flowOf(emptyList()) else projectRulesFlow(ws.path)
        }

    /** 全局规则流，供管理界面观察。 */
    val globalRulesFlow: Flow<List<PermissionRule>> = flow {
        ensureGlobalLoaded()
        emitAll(globalState.filterNotNull())
    }

    /** 一次性读取全部全局规则（备份用）。 */
    suspend fun getGlobalRulesOnce(): List<PermissionRule> {
        ensureGlobalLoaded()
        return globalState.value ?: emptyList()
    }

    internal suspend fun refreshGlobalAfterBackupRollback() = mutex.withLock {
        globalState.value = loadFromFile(globalFile, globalState.value)
    }

    internal suspend fun restoreGlobalForBackup(
        rules: List<PermissionRule>,
        write: suspend (File, String) -> Unit
    ): suspend () -> Unit = mutex.withLock {
        val before = loadFromFile(globalFile, globalState.value)
        val content = JSON.encodeToString(PermissionFile.serializer(), rules.toPermissionFile())
        write(globalFile, content)
        globalState.value = rules
        val rollback: suspend () -> Unit = {
            mutex.withLock {
                if (globalState.value == rules) globalState.value = before
            }
        }
        rollback
    }

    /** 普通配置写入不得覆盖损坏文件；显式备份恢复走 [restoreGlobalForBackup]。 */
    suspend fun setGlobalRules(rules: List<PermissionRule>) {
        editGlobal {
            it.clear()
            it.addAll(rules)
        }
    }

    /** 指定工作区的项目规则流，供管理界面观察。 */
    fun projectRulesFlow(workspacePath: String): Flow<List<PermissionRule>> {
        val state = getProjectState(workspacePath)
        return flow {
            ensureProjectLoaded(workspacePath)
            emitAll(state.filterNotNull())
        }
    }

    /** UI 用：界面当前选中工作区的生效规则。工具评估请用 [loadEffectiveFor]，避免用错工作区。 */
    suspend fun loadEffectiveForCurrentProject(): List<PermissionRule> =
        loadEffectiveFor(workspaceRepository.currentPath())

    /**
     * 评估/记忆用：指定工作区的项目规则 + 全局规则合并（项目在前）。一次性读取快照。
     *
     * 必须传「发起这次工具调用的会话所绑定的工作区」——界面当前选中的工作区在多会话并行、
     * 或权限弹窗挂起期间被切换时都可能与会话工作区不一致，用错会把授权写到别的工作区。
     */
    suspend fun loadEffectiveFor(workspacePath: String): List<PermissionRule> {
        ensureGlobalLoaded()
        val global = globalState.value ?: emptyList()
        ensureProjectLoaded(workspacePath)
        val project = getProjectState(workspacePath).value ?: emptyList()
        return project + global
    }

    /**
     * 按 scope 新增规则。PROJECT 写入 [workspacePath] 指向的工作区——由调用方传
     * 「发起这次调用的会话工作区」，本方法不能自己取界面当前工作区。
     */
    /** 在挂起前固定工作区，后续 IO 不再读取当前项目；插件侧审批记忆用。 */
    class ProjectContext internal constructor(internal val workspacePath: String)

    fun captureProject(workspacePath: String): ProjectContext = ProjectContext(workspacePath)

    suspend fun addToProject(project: ProjectContext, rule: PermissionRule) =
        add(PermissionScope.PROJECT, rule, project.workspacePath)

    suspend fun add(scope: PermissionScope, rule: PermissionRule, workspacePath: String) {
        val saved = when (scope) {
            PermissionScope.GLOBAL -> editGlobal { if (rule !in it) it.add(rule) }
            PermissionScope.PROJECT -> editProject(workspacePath) { if (rule !in it) it.add(rule) }
        }
        if (saved) FileLogger.i(TAG, "记忆授权规则[$scope]: ${rule.toolName} ${rule.pattern}")
    }

    suspend fun removeGlobalRule(rule: PermissionRule) {
        editGlobal { it.remove(rule) }
    }

    suspend fun removeProjectRule(projectName: String, rule: PermissionRule) {
        editProject(projectPathByName(projectName)) { it.remove(rule) }
    }

    suspend fun promoteToGlobal(projectName: String, rule: PermissionRule) {
        val path = projectPathByName(projectName)
        val projectFile = projectFileForPath(path)
        mutex.withLock {
            withContext(Dispatchers.IO) {
                // 两端都能完整读取后再提升，先确保全局规则落盘，避免丢掉项目原有规则。
                val project = readRules(projectFile)?.toMutableList() ?: return@withContext
                if (!project.remove(rule)) return@withContext
                val global = readRules(globalFile) ?: return@withContext
                if (rule !in global && !save(globalFile, globalState, global + rule)) return@withContext
                if (!save(projectFile, getProjectState(path), project)) return@withContext
                FileLogger.i(TAG, "提升为全局: ${rule.toolName} ${rule.pattern}")
            }
        }
    }

    /** 按工作区名解析路径；列表里找不到时退回当前工作区（UI 操作的对象通常就是它）。 */
    private fun projectPathByName(projectName: String): String =
        workspaceRepository.workspaces.value.firstOrNull { it.name == projectName }?.path
            ?: workspaceRepository.currentPath()

    // ── 内部写入 ────────────────────────────────────────────────

    internal suspend fun editGlobal(mutate: (MutableList<PermissionRule>) -> Unit): Boolean =
        edit(globalFile, globalState, mutate)

    internal suspend fun editProject(workspacePath: String, mutate: (MutableList<PermissionRule>) -> Unit): Boolean =
        edit(projectFileForPath(workspacePath), getProjectState(workspacePath), mutate)

    private suspend fun edit(
        file: File,
        state: MutableStateFlow<List<PermissionRule>?>,
        mutate: (MutableList<PermissionRule>) -> Unit
    ): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            // 评估用的缓存可能是上次成功值或默认规则，不能作为写回依据。
            val rules = readRules(file)?.toMutableList() ?: return@withContext false
            mutate(rules)
            save(file, state, rules)
        }
    }
}
