package com.aharou.feature.workspace.data.repository

import android.content.Context
import android.net.Uri
import android.content.Intent
import com.aharou.feature.workspace.domain.SafTreeFileAccess
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aharou.core.datastore.preferencesCorruptionHandler
import com.aharou.R
import com.aharou.core.util.FileLogger
import com.aharou.core.util.shellQuote
import com.aharou.feature.agent.domain.container.ConnectionState
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.workspace.domain.PathHomeResolver
import com.aharou.feature.workspace.domain.UriPathResolver
import com.aharou.feature.workspace.domain.model.Workspace
import com.aharou.feature.workspace.domain.model.WorkspaceType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private val Context.workspaceDataStore by preferencesDataStore(
    name = "workspace_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/**
 * 管理 App 内的"工作区/项目"。
 *
 * **本地模式**：所有项目放在内部私有目录 `filesDir/projects/<name>` 下——ext4 真实路径，
 * [java.io.File] 工具与 PRoot 容器挂载都能直接使用，无需运行时存储权限，且支持 symlink。
 *
 * **远程模式**：工作区 = 远程 SSH 服务器上 `remoteWorkspacePath` 下的子文件夹。
 * 列表/新建/删除通过 SFTP 操作远程目录，[Workspace.path] 为远程绝对路径。
 *
 * 当前选中的工作区名持久化在 DataStore 中，重启后保留（本地/远程共用同一份名字）。
 */
@Singleton
class WorkspaceRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val executionModeHolder: ExecutionModeHolder,
    private val remoteSshConnection: RemoteSshConnection,
    private val pathHomeResolver: PathHomeResolver,
    private val sessionUseCase: SessionUseCase,
    private val generalSettingsRepository: GeneralSettingsRepository
) {
    /**
     * 外部工作区记录的读改写互斥。
     *
     * `readExternalWorkspaces()` 与 `writeExternalWorkspaces()` 是两次独立操作，中间夹着
     * 「判重 / 改名 / 过滤」的真实判断；不加锁时两个并发操作（选择器回调与刷新）会读到同一份
     * 旧快照，后写的把先写的记录直接覆盖掉，表现为「刚加的工作区不见了」。
     */
    private val externalMutex = Mutex()
    private val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    @Volatile private var trees: Map<String, String> = emptyMap()

    internal fun usesTree(path: String): Boolean = isLocal() && path in trees

    internal fun treeAccess(path: String): SafTreeFileAccess? {
        val grant = trees[path] ?: return null
        return SafTreeFileAccess(context, path, Uri.parse(grant), pathHomeResolver.home()) { trees[path] == grant }
    }

    /** 操作失败时给 UI 的提示文案（目录不可写/无法解析/删除失败等），消费后置 null。 */
    private val _addError = MutableStateFlow<String?>(null)
    val addError: StateFlow<String?> = _addError.asStateFlow()

    /** UI 消费添加失败提示后调用，清除待展示的文案。 */
    fun consumeAddError() {
        _addError.value = null
    }

    /**
     * 重命名失败的具体原因。
     *
     * 重命名有六条失败路径（名称非法 / 重名 / 目录状态 / 目录重命名失败 / 远程移动失败 /
     * 会话记录迁移失败），以前它们通通 `return null`，界面只能弹一句「名称不合法、已重名，
     * 或目录状态不允许」——三条都可能，用户无从判断该改哪个。
     */
    private val _renameError = MutableStateFlow<String?>(null)
    val renameError: StateFlow<String?> = _renameError.asStateFlow()

    fun consumeRenameError() {
        _renameError.value = null
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val DEFAULT_WORKSPACE = "default"
        private val json = Json { ignoreUnknownKeys = true }

        /** 外部工作区记录 → 工作区列表；[isDir] 判定目录当前是否存在，决定 available。 */
        internal fun mapExternalWorkspaces(
            records: List<ExternalWorkspaceRecord>,
            isDir: (String) -> Boolean
        ): List<Workspace> = records.map { rec ->
            Workspace(
                name = rec.name,
                path = rec.path,
                type = WorkspaceType.EXTERNAL_LOCAL,
                available = isDir(rec.path)
            )
        }

        /** 生成不与现有工作区重名的目录名，冲突时追加 " (n)" 后缀。 */
        internal fun uniqueName(base: String, existing: Set<String>): String {
            if (base !in existing) return base
            var i = 2
            while ("$base ($i)" in existing) i++
            return "$base ($i)"
        }
    }

    private val currentNameKey = stringPreferencesKey("current_workspace_name")

    /**
     * 当前工作区名按模式分开存：本地沿用原 key，远程按服务器（host:port）单独存。
     * 共用一个 key 时，切到远程会把本地选中的工作区名覆盖成远程的，切回本地就丢了。
     */
    private fun currentNameKeyForMode(): androidx.datastore.preferences.core.Preferences.Key<String> {
        if (isLocal()) return currentNameKey
        val cfg = remoteSshConnection.config
        val suffix = if (cfg != null) "${cfg.host}:${cfg.port}" else ""
        return stringPreferencesKey("current_workspace_name_remote_$suffix")
    }
    private val externalWarningDismissedKey = booleanPreferencesKey("external_workspace_warning_dismissed")
    val externalWarningDismissed = context.workspaceDataStore.data
        .map { it[externalWarningDismissedKey] ?: false }

    suspend fun setExternalWarningDismissed(dismissed: Boolean) {
        context.workspaceDataStore.edit { it[externalWarningDismissedKey] = dismissed }
    }

    /** 外部本地工作区列表（用户所选设备目录），JSON 序列化持久化，重启保留。 */
    private val externalWorkspacesKey = stringPreferencesKey("external_workspaces")

    /**
     * 所有项目的父目录，固定用内部 filesDir（app 私有 ext4）。
     *
     * 必须是 ext4：外部私有目录（getExternalFilesDir）落在 emulated/FUSE 存储，内核拒绝
     * symlink()，npm/pnpm/yarn/git 建软链时会 `EACCES symlink` 而失败。filesDir 是 ext4，
     * symlink 原生可用，所有工具链零配置即可跑。对外可见性由 DocumentsProvider 暴露，不依赖物理位置。
     */
    private val projectsRoot: File by lazy {
        File(context.filesDir, "projects").apply { mkdirs() }
    }

    private val _workspaces = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = _workspaces.asStateFlow()

    /** 移除外部本地工作区时是否一并删除其聊天记录（供删除确认文案判断）。 */
    val deleteExternalWorkspaceSessionsFlow: Flow<Boolean> =
        generalSettingsRepository.deleteExternalWorkspaceSessionsFlow

    private val _current = MutableStateFlow<Workspace?>(null)
    val current: StateFlow<Workspace?> = _current.asStateFlow()

    /** 远程工作区初始化失败（根路径/默认工作区创建失败）的提示文案；UI 消费后置 null。 */
    private val _initError = MutableStateFlow<String?>(null)
    val initError: StateFlow<String?> = _initError.asStateFlow()

    /** UI 消费错误提示后调用，清除待展示的文案。 */
    fun consumeInitError() {
        _initError.value = null
    }

    /** 扫描并恢复上次选中的工作区；首次启动本地模式会创建默认工作区。应在 App/ViewModel 启动时调用一次。 */
    suspend fun initialize() = withContext(Dispatchers.IO) {
        // 远程模式：等 SSH 连接就绪后再列工作区，避免启动时序竞争
        if (!isLocal()) {
            waitForConnection()
            ensureRemoteWorkspaceRoot()
        }
        // 清掉上一个模式遗留的当前工作区：它不属于本模式的列表，留着会让下面的可达性校验
        // 误判为“当前工作区失效”而回退，并把本模式已保存的选择覆盖掉。
        _current.value = null
        refreshWorkspaces()
        // 没有可用工作区时创建默认工作区（本地/远程一致），保证 AI 始终有可用目录；
        // 全部工作区失联（如唯一外部目录被删除）也走这里，避免 currentPath 回退到父目录。
        if (_workspaces.value.none { it.available }) {
            val created = if (isLocal()) createLocalFallbackWorkspace() else {
                val fallbackName = uniqueName(DEFAULT_WORKSPACE, _workspaces.value.map { it.name }.toSet())
                createWorkspace(fallbackName)
            }
            refreshWorkspaces()
            if (!isLocal() && created == null && remoteSshConnection.isConnected()) {
                _initError.value = context.getString(R.string.workspace_remote_default_create_failed)
            }
        }

        val savedName = context.workspaceDataStore.data.first()[currentNameKeyForMode()]
        val saved = savedName?.let { name -> _workspaces.value.firstOrNull { it.name == name } }
        val target = saved?.takeIf { it.available }
            ?: _workspaces.value.firstOrNull { it.available }
        if (saved != null && !saved.available) {
            _initError.value = target?.let {
                context.getString(R.string.workspace_unavailable_fallback, saved.name, it.name)
            } ?: context.getString(R.string.workspace_unavailable_current, saved.name)
            FileLogger.w(TAG, "上次工作区不可用，回退: ${saved.name} -> ${target?.name}")
        }
        _current.value = target
        val location = if (isLocal()) projectsRoot.absolutePath else remoteSshConnection.config?.remoteWorkspacePath ?: ""
        FileLogger.i(TAG, "工作区初始化完成，当前: ${target?.name}，根目录: $location")
        // 远程模式：选中工作区后更新符号链接，让 Bash 的 ~/workspace 指向当前工作区
        if (!isLocal() && target != null) {
            remoteSshConnection.updateWorkspaceSymlink(target.path)
        }
    }

    private fun isLocal(): Boolean =
        executionModeHolder.currentMode() != ExecutionMode.REMOTE_SSH

    /** 远程模式下等待 SSH 连接就绪（最多 5 秒），避免启动时序竞争。 */
    /** 远程模式下挂起等待 SSH 连接就绪（CONNECTED）；连接失败（FAILED）则提前返回，保持空工作区。 */
    private suspend fun waitForConnection() {
        val state = remoteSshConnection.connectionState.first {
            it == ConnectionState.CONNECTED || it == ConnectionState.FAILED
        }
        if (state == ConnectionState.FAILED) {
            FileLogger.w(TAG, "SSH 连接失败，工作区保持空")
        }
    }

    /** 远程模式：确保 remoteWorkspacePath 存在（用户填写的路径可能尚不存在），不存在则 mkdir -p 创建。
     *  @return 是否成功；连接不可用时不提示直接返回 false。 */
    private suspend fun ensureRemoteWorkspaceRoot(): Boolean {
        val cfg = remoteSshConnection.config ?: return false
        if (!remoteSshConnection.isConnected()) return false
        val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
        if (wsRoot.isEmpty()) return false
        val exit = execRemoteExit("mkdir -p ${shellQuote(wsRoot)}")
        if (exit != 0) {
            FileLogger.w(TAG, "创建远程工作区根目录失败: $wsRoot (exit=$exit)")
            _initError.value = context.getString(R.string.workspace_remote_root_create_failed)
            return false
        }
        return true
    }

    /** 重新扫描工作区可用性（打开面板、拔插存储后调用），失联项置灰并在必要时回退当前工作区。 */
    suspend fun refreshAvailability() = withContext(Dispatchers.IO) {
        refreshWorkspaces()
    }

    /** 重新读取工作区目录列表。本地扫 projectsRoot + 外部本地工作区，远程 exec ls remoteWorkspacePath。 */
    private suspend fun refreshWorkspaces() {
        _workspaces.value = if (isLocal()) refreshLocalWorkspaces() else refreshRemoteWorkspaces()
        ensureCurrentReachable()
    }

    /**
     * 刷新后校验当前工作区：已被移除或不可用（目录被移动/删除）时回退到第一个可用工作区，
     * 并在实际发生切换时通过 [_initError] 提示用户。
     */
    private suspend fun ensureCurrentReachable() {
        val current = _current.value ?: return
        val matched = _workspaces.value.firstOrNull { it.name == current.name }
        if (matched != null && matched.available) return
        var fallback = _workspaces.value.firstOrNull { it.available }
        if (fallback == null && isLocal()) {
            fallback = createLocalFallbackWorkspace()
        }
        _current.value = fallback
        context.workspaceDataStore.edit { prefs ->
            val key = currentNameKeyForMode()
            if (fallback != null) prefs[key] = fallback.name else prefs.remove(key)
        }
        if (fallback != null && fallback.name != current.name) {
            _initError.value = context.getString(R.string.workspace_unavailable_fallback, current.name, fallback.name)
        }
        FileLogger.w(TAG, "当前工作区不可用，回退: ${current.name} -> ${fallback?.name}")
    }

    private suspend fun createLocalFallbackWorkspace(): Workspace? {
        val fallbackName = uniqueName(DEFAULT_WORKSPACE, _workspaces.value.map { it.name }.toSet())
        val fallbackDir = File(projectsRoot, fallbackName)
        if (!fallbackDir.isDirectory && !fallbackDir.mkdirs()) return null
        _workspaces.value = refreshLocalWorkspaces()
        return _workspaces.value.firstOrNull { it.name == fallbackName && it.available }
    }

    private suspend fun refreshLocalWorkspaces(): List<Workspace> {
        // 只认非隐藏目录：projects/ 里还可能存在 .aharou 这类配置/残留目录，
        // 扫进来会被当成工作区列给用户（且删了下次扫描又出现）。
        val internal = projectsRoot.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            ?.map { Workspace(name = it.name, path = it.absolutePath) }
            ?: emptyList()
        // 外部本地工作区：失联（目录被移动/删除）时保留记录并标记不可用，目录恢复后自动重新可用
        val external = externalMutex.withLock {
            val records = readExternalWorkspaces() ?: return@withLock emptyList()
            trees = records.filter { it.viaTree }.associate { it.path to it.uri }
            mapExternalWorkspaces(records) { path ->
                if (path in trees) runCatching { treeAccess(path)?.available() == true }.getOrDefault(false)
                else File(path).isDirectory
            }
        }
        return internal + external
    }

    /** exec 列出 remoteWorkspacePath 下的子目录作为工作区（不用 SFTP，避免 sshj Buffer bug）。 */
    private suspend fun refreshRemoteWorkspaces(): List<Workspace> {
        val cfg = remoteSshConnection.config ?: run {
            FileLogger.w(TAG, "远程工作区列表失败：SSH 未配置")
            return emptyList()
        }
        val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
        return runCatching {
            // 列表中的路径直接用于删除；按行切分或 trim 会让含换行、尾空格的目录指向其他目标。
            val output = execRemote(
                "for d in ${shellQuote(wsRoot)}/*/; do [ -d \"\$d\" ] && printf '%s\\000' \"\${d%/}\"; done 2>/dev/null"
            )
            output.split('\u0000').dropLast(1).filter { it.substringBeforeLast('/', "") == wsRoot && it.isNotEmpty() }
                .sortedBy { it.substringAfterLast('/').lowercase() }
                .map { path ->
                    Workspace(name = path.substringAfterLast('/'), path = path, type = WorkspaceType.REMOTE)
                }
        }.getOrElse {
            FileLogger.w(TAG, "远程工作区列表失败: $wsRoot", it)
            emptyList()
        }
    }

    /** 同步执行远程命令并返回 stdout（供工作区列表/新建/删除用）。 */
    private suspend fun execRemote(command: String): String =
        withContext(Dispatchers.IO) {
            val session = remoteSshConnection.startExecSession(command)
            try {
                val output = java.io.BufferedReader(java.io.InputStreamReader(session.inputStream)).readText()
                runCatching { session.close() }
                output
            } catch (e: Exception) {
                runCatching { session.close() }
                throw e
            }
        }

    /** 同步执行远程命令并返回退出码。 */
    private suspend fun execRemoteExit(command: String): Int =
        withContext(Dispatchers.IO) {
            val session = remoteSshConnection.startExecSession(command)
            try {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (session.inputStream.read(buffer) != -1) Unit
                session.close()
                session.exitStatus ?: -1
            } catch (e: Exception) {
                runCatching { session.close() }
                if (e is kotlinx.coroutines.CancellationException) throw e
                -1
            }
        }

    /** 切换当前工作区并持久化。 */
    suspend fun selectWorkspace(name: String) = selectWorkspaceBy { it.name == name }

    /**
     * 按路径切换当前工作区。
     *
     * 供「工作区跟着会话走」的场景使用：会话记的是 workspacePath，与切换入口那边
     * 拿到的名字不是一回事（外部工作区的名字可能被 sanitize 过）。
     */
    suspend fun selectWorkspaceByPath(path: String) = selectWorkspaceBy { it.path == path }

    /**
     * 切到刚创建、还没进 `_workspaces` 列表的工作区。
     *
     * `createUniqueWorkspace` 不自带刷新，不先刷一下列表的话 [selectWorkspaceByPath] 会在
     * 列表里找不到目标而静默不切；而刷新会在 [ensureCurrentReachable] 里重新校验当前工作区，
     * 所以这里只用于「当前工作区健在、只是要换成新建的那个」的场景。
     */
    suspend fun switchToNewWorkspace(path: String) {
        refreshWorkspaces()
        selectWorkspaceByPath(path)
    }

    private suspend fun selectWorkspaceBy(match: (Workspace) -> Boolean) = withContext(Dispatchers.IO) {
        val target = _workspaces.value.firstOrNull { it.available && match(it) } ?: return@withContext
        _current.value = target
        context.workspaceDataStore.edit { it[currentNameKeyForMode()] = target.name }
        FileLogger.i(TAG, "切换工作区: ${target.name}")
        // 远程模式：切换后更新符号链接指向新工作区
        if (!isLocal()) {
            remoteSshConnection.updateWorkspaceSymlink(target.path)
        }
    }

    /**
     * 新建工作区目录。名称会被清洗为安全的文件夹名。
     * 本地模式 mkdirs projectsRoot/name；远程模式 SFTP mkdirs remoteWorkspacePath/name。
     * @return 创建成功的 [Workspace]；名称非法或已存在返回 null。
     */
    suspend fun createWorkspace(rawName: String): Workspace? = withContext(Dispatchers.IO) {
        val name = sanitize(rawName)
        if (name.isEmpty()) {
            FileLogger.w(TAG, "新建工作区失败：名称非法 '$rawName'")
            return@withContext null
        }
        if (isLocal()) {
            val dir = File(projectsRoot, name)
            if (dir.exists() || _workspaces.value.any { it.name == name }) {
                FileLogger.w(TAG, "新建工作区失败：已存在 '$name'")
                return@withContext null
            }
            if (!dir.mkdirs()) {
                FileLogger.e(TAG, "新建工作区失败：无法创建目录 ${dir.absolutePath}")
                return@withContext null
            }
            refreshWorkspaces()
            FileLogger.i(TAG, "新建工作区: $name")
            Workspace(name = name, path = dir.absolutePath)
        } else {
            val cfg = remoteSshConnection.config ?: return@withContext null
            val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
            val remotePath = "$wsRoot/$name"
            runCatching {
                if (execRemoteExit("test -d ${shellQuote(remotePath)}") == 0) {
                    FileLogger.w(TAG, "新建工作区失败：已存在 '$name'")
                    return@withContext null
                }
                execRemoteExit("mkdir -p ${shellQuote(remotePath)}")
            }.getOrElse {
                FileLogger.e(TAG, "远程新建工作区失败: $remotePath", it)
                return@withContext null
            }
            refreshWorkspaces()
            FileLogger.i(TAG, "新建工作区(远程): $name")
            Workspace(name = name, path = remotePath, type = WorkspaceType.REMOTE)
        }
    }

    /**
     * 同 [createWorkspace]，但重名时自动加「(2)」「(3)」后缀。
     * 供「克隆到新工作区」这类由系统推导名称的调用方使用——用户已经填了名字，
     * 不该因为撞上历史工作区就直接失败。
     */
    suspend fun createUniqueWorkspace(rawName: String): Workspace? {
        if (sanitize(rawName).isEmpty()) return null
        val taken = _workspaces.value.map { it.name }.toSet()
        return createWorkspace(uniqueName(sanitize(rawName), taken))
    }

    internal fun planLocalBackupWorkspace(rawName: String, reserved: Set<String>): Workspace {
        val name = sanitize(rawName)
        require(name.isNotEmpty() && name != "." && name != ".." && !name.startsWith("."))
        val existing = File(projectsRoot, name)
        val root = projectsRoot.canonicalFile
        require(existing.canonicalFile.parentFile == root)
        val occupied = projectsRoot.list()?.toSet().orEmpty() + reserved
        val resolved = if (existing.isDirectory && name !in reserved) name else uniqueName(name, occupied)
        return Workspace(resolved, File(projectsRoot, resolved).absolutePath, WorkspaceType.INTERNAL)
    }

    internal suspend fun refreshAfterBackupRestore() {
        if (isLocal()) refreshWorkspaces()
    }

    /**
     * 注册用户所选设备目录为外部本地工作区（双向直读该目录，不复制）。
     * 校验：能解析为真实路径、是目录、可写。与现有工作区同名时自动加后缀。
     * @return 注册成功的 [Workspace]；校验失败返回 null（同时通过 [addError] 给出提示文案）。
     */
    suspend fun addExternalWorkspace(uri: Uri): Workspace? = withContext(Dispatchers.IO) {
        if (!isLocal()) return@withContext null
        val path = runCatching { UriPathResolver.toFilePath(context, uri)?.trimEnd('/') }.getOrNull()
        if (uri.scheme != "content" || path.isNullOrBlank() || ':' in path) {
            _addError.value = context.getString(R.string.workspace_external_unresolvable)
            return@withContext null
        }
        val accepted = externalMutex.withLock {
            val records = readExternalWorkspaces() ?: return@withLock false
            val previous = records.firstOrNull { it.path == path }
            val resolver = context.contentResolver
            val hadGrant = resolver.persistedUriPermissions.any { it.uri == uri }
            val dir = File(path)
            val direct = previous?.viaTree != true && dir.isDirectory && dir.canRead() && dir.canWrite() &&
                (android.os.Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()) &&
                !path.contains("/Android/data/") && !path.contains("/Android/obb/")
            var saved = false
            try {
                runCatching { resolver.takePersistableUriPermission(uri, grantFlags) }
                if (!direct && !SafTreeFileAccess(context, path, uri, pathHomeResolver.home()) { true }.available()) {
                    _addError.value = context.getString(R.string.workspace_external_unwritable)
                    return@withLock false
                }
                val names = (_workspaces.value.map { it.name } + records.map { it.name }).toSet()
                val name = previous?.name ?: uniqueName(sanitize(dir.name).ifBlank { DEFAULT_WORKSPACE }, names)
                val record = ExternalWorkspaceRecord(name, path, uri.toString(), viaTree = !direct)
                val updated = if (previous == null) records + record else records.map { if (it == previous) record else it }
                writeExternalWorkspaces(updated)
                saved = true
                if (previous != null && previous.uri != record.uri && updated.none { it.uri == previous.uri }) {
                    releaseUriGrant(Uri.parse(previous.uri), grantFlags)
                }
                true
            } finally {
                if (!saved && !hadGrant && records.none { it.uri == uri.toString() }) releaseUriGrant(uri, grantFlags)
            }
        }
        if (!accepted) return@withContext null
        refreshWorkspaces()
        _workspaces.value.firstOrNull { it.path == path && it.available && it.type == WorkspaceType.EXTERNAL_LOCAL }
    }

    private fun releaseUriGrant(uri: Uri, flags: Int) {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, flags) }
    }

    /** 删除工作区。内部/远程工作区连同文件与会话记录删除；外部本地工作区只解除关联，不删除物理目录，
     *  其会话记录是否一并删除由「偏好设置」中的开关决定。
     *  若删的是当前工作区，则自动切到剩余的第一个。 */
    suspend fun deleteWorkspace(name: String) = withContext(Dispatchers.IO) {
        val target = _workspaces.value.firstOrNull { it.name == name } ?: return@withContext
        if (isLocal() == (target.type == WorkspaceType.REMOTE)) return@withContext
        if (target.type == WorkspaceType.EXTERNAL_LOCAL) {
            val removed = externalMutex.withLock {
                val records = readExternalWorkspaces() ?: return@withLock false
                val hit = records.firstOrNull { it.name == name && it.path == target.path } ?: return@withLock false
                val remaining = records - hit
                writeExternalWorkspaces(remaining)
                if (remaining.none { it.uri == hit.uri }) releaseUriGrant(Uri.parse(hit.uri), grantFlags)
                true
            }
            if (!removed) return@withContext
            if (generalSettingsRepository.deleteExternalWorkspaceSessions()) {
                sessionUseCase.deleteSessionsByWorkspace(target.path)
            }
            FileLogger.i(TAG, "移除外部工作区关联: $name")
        } else if (target.type == WorkspaceType.INTERNAL) {
            val dir = File(projectsRoot, name)
            if (runCatching { com.aharou.feature.workspace.domain.deleteTree(dir) }.isFailure) {
                FileLogger.w(TAG, "删除工作区目录失败，目录仍在: ${dir.absolutePath}")
                _addError.value = context.getString(R.string.workspace_delete_failed, name)
                return@withContext
            }
            target?.let { sessionUseCase.deleteSessionsByWorkspace(it.path) }
        } else {
            val cfg = remoteSshConnection.config
            val deleted = try {
                val root = cfg?.let { pathHomeResolver.expandHome(it.remoteWorkspacePath.trimEnd('/')) }
                root != null && name.isNotEmpty() && name != "." && name != ".." && '/' !in name &&
                    target.path == "$root/$name" &&
                    execRemoteExit("rm -rf -- ${shellQuote(target.path)} 2>&1") == 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.e(TAG, "远程删除工作区失败", e)
                false
            }
            if (!deleted) {
                _addError.value = context.getString(R.string.workspace_delete_failed, name)
                return@withContext
            }
            sessionUseCase.deleteSessionsByWorkspace(target.path)
        }
        refreshWorkspaces()
        FileLogger.i(TAG, "删除工作区: $name")
    }

    /**
     * 重命名工作区。
     *
     * - 内部工作区：连同 `filesDir/projects/<name>` 的目录一起改名，并把该工作区的会话记录迁到新路径。
     * - 外部本地工作区：只改列表里的显示名——用户自己的目录不动，路径不变，会话无需迁移。
     * - 远程工作区：对服务器上的目录执行 `mv`，成功后同样迁移会话路径（选中它时再更新软链）。
     *
     * 改名的正是当前工作区时，同步更新 DataStore 里的当前工作区名与 [current]。
     * @return 改名后的 [Workspace]；名称非法、重名或改名失败返回 null。
     */
    suspend fun renameWorkspace(oldName: String, rawNewName: String): Workspace? = withContext(Dispatchers.IO) {
        _renameError.value = null
        val target = _workspaces.value.firstOrNull { it.name == oldName } ?: return@withContext null
        val newName = sanitize(rawNewName)
        if (newName.isEmpty()) {
            _renameError.value = context.getString(R.string.workspace_rename_invalid)
            FileLogger.w(TAG, "重命名工作区失败：名称非法 '$rawNewName'")
            return@withContext null
        }
        if (newName == oldName) return@withContext target
        if (_workspaces.value.any { it.name != oldName && it.name.equals(newName, ignoreCase = true) }) {
            _renameError.value = context.getString(R.string.workspace_name_exists)
            FileLogger.w(TAG, "重命名工作区失败：已存在 '$newName'")
            return@withContext null
        }

        val newPath = when (target.type) {
            WorkspaceType.INTERNAL -> {
                val oldDir = File(projectsRoot, oldName)
                val newDir = File(projectsRoot, newName)
                if (!oldDir.isDirectory || newDir.exists()) {
                    _renameError.value = context.getString(R.string.workspace_rename_dir_conflict)
                    FileLogger.w(TAG, "重命名工作区失败：目录状态不允许 $oldName -> $newName")
                    return@withContext null
                }
                if (!oldDir.renameTo(newDir)) {
                    _renameError.value = context.getString(R.string.workspace_rename_dir_failed)
                    FileLogger.e(TAG, "重命名工作区失败：无法重命名目录 ${oldDir.absolutePath}")
                    return@withContext null
                }
                newDir.absolutePath
            }

            WorkspaceType.EXTERNAL_LOCAL -> {
                val renamed = externalMutex.withLock {
                    val records = readExternalWorkspaces() ?: return@withLock false
                    if (records.none { it.path == target.path }) return@withLock false
                    writeExternalWorkspaces(
                        records.map { if (it.path == target.path) it.copy(name = newName) else it }
                    )
                    true
                }
                if (!renamed) {
                    FileLogger.w(TAG, "重命名工作区失败：外部工作区记录不存在 ${target.path}")
                    return@withContext null
                }
                target.path
            }

            WorkspaceType.REMOTE -> {
                val cfg = remoteSshConnection.config ?: return@withContext null
                val wsRoot = pathHomeResolver.expandHome(cfg.remoteWorkspacePath.trimEnd('/'))
                val newRemotePath = "$wsRoot/$newName"
                val moved = runCatching {
                    if (execRemoteExit("test -e ${shellQuote(newRemotePath)}") == 0) {
                        FileLogger.w(TAG, "重命名工作区失败：远程已存在 $newRemotePath")
                        false
                    } else {
                        execRemoteExit("mv ${shellQuote(target.path)} ${shellQuote(newRemotePath)}") == 0
                    }
                }.getOrElse {
                    FileLogger.e(TAG, "重命名工作区失败：远程 mv ${target.path} -> $newRemotePath", it)
                    false
                }
                if (!moved) {
                    _renameError.value = context.getString(R.string.workspace_rename_remote_failed)
                    return@withContext null
                }
                newRemotePath
            }
        }

        // 目录已改名，会话归属必须跟着走；迁移失败就把目录改回去，不留半途状态。
        if (newPath != target.path) {
            val migrated = runCatching { sessionUseCase.updateSessionsWorkspacePath(target.path, newPath) }
                .getOrElse {
                    FileLogger.e(TAG, "重命名工作区失败：会话路径迁移异常", it)
                    -1
                }
            if (migrated < 0) {
                _renameError.value = context.getString(R.string.workspace_rename_migrate_failed)
                runCatching {
                    when (target.type) {
                        WorkspaceType.INTERNAL ->
                            File(projectsRoot, newName).renameTo(File(projectsRoot, oldName))
                        WorkspaceType.REMOTE ->
                            execRemoteExit("mv ${shellQuote(newPath)} ${shellQuote(target.path)}") == 0
                        else -> false
                    }
                }.onFailure { FileLogger.e(TAG, "重命名工作区回滚失败: $newPath -> ${target.path}", it) }
                return@withContext null
            }
        }

        // 先落 current 再刷新：refreshWorkspaces() 里的 ensureCurrentReachable() 按名字校验当前工作区，
        // 旧名此时已不在列表里，会被判成「不可用」而回退到别的工作区（还弹一次误导提示）——结果是
        // 重命名当前工作区变成切换工作区，后面那段 if 也再不会成立。
        if (_current.value?.name == oldName) {
            _current.value = Workspace(name = newName, path = newPath, type = target.type)
            context.workspaceDataStore.edit { it[currentNameKeyForMode()] = newName }
            if (target.type == WorkspaceType.REMOTE) {
                runCatching { remoteSshConnection.updateWorkspaceSymlink(newPath) }
            }
        }

        refreshWorkspaces()
        val renamed = _workspaces.value.firstOrNull { it.path == newPath }
            ?: Workspace(name = newName, path = newPath, type = target.type)
        FileLogger.i(TAG, "重命名工作区: $oldName -> ${renamed.name}")
        renamed
    }

    /** 外部本地工作区持久化记录。 */
    @Serializable
    internal data class ExternalWorkspaceRecord(
        val name: String,
        val path: String,
        val uri: String,
        val viaTree: Boolean = false
    )

    private suspend fun readExternalWorkspaces(): List<ExternalWorkspaceRecord>? = try {
        val raw = context.workspaceDataStore.data.first()[externalWorkspacesKey]
        if (raw == null) emptyList() else json.decodeFromString<List<ExternalWorkspaceRecord>>(raw)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.w(TAG, "外部工作区记录不可用，保留原记录：${e.javaClass.simpleName}")
        null
    }

    private suspend fun writeExternalWorkspaces(list: List<ExternalWorkspaceRecord>) {
        context.workspaceDataStore.edit { it[externalWorkspacesKey] = json.encodeToString(list) }
        trees = list.filter { it.viaTree }.associate { it.path to it.uri }
    }

    /** 当前工作区的路径，供 projectRoot / 命令执行目录使用。
     * 本地模式返回宿主工作区绝对路径；远程模式返回选中工作区的远程绝对路径（命令 cd 到此）。
     * 无选中时本地回退到项目根目录，远程回退到配置的 remoteWorkspacePath。 */
    fun currentPath(): String {
        if (!isLocal()) {
            return _current.value?.path
                ?: remoteSshConnection.config?.remoteWorkspacePath
                    ?.let { pathHomeResolver.expandHome(it) }
                    ?.takeIf { it.isNotBlank() }
                ?: "/"
        }
        return _current.value?.path ?: projectsRoot.absolutePath
    }

    /** 目录里除 App 自己的元数据（.aicode / .aharou）之外是否没有任何条目。
     * 远程模式一律当作非空，沿用「克隆到新工作区」的旧行为（本地才有 File 可查）。 */
    fun isDirEmpty(path: String): Boolean {
        if (!isLocal() || usesTree(path)) return false
        val entries = File(path).listFiles() ?: return false
        return entries.none { it.name != ".aicode" && it.name != ".aharou" }
    }

    /** 仅保留字母数字、下划线、连字符、点和空格，去掉路径分隔符等危险字符。 */
    private fun sanitize(raw: String): String =
        raw.trim()
            .replace(Regex("[^A-Za-z0-9 ._\\u4e00-\\u9fa5-]"), "")
            .trim()
            .take(64)
}
