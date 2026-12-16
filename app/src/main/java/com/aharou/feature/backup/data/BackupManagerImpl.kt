package com.aharou.feature.backup.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.aharou.R
import com.aharou.core.security.KeystoreCipher
import com.aharou.core.util.FileLogger
import com.aharou.core.util.GitIgnoreMatcher
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.TodoItemEntity
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.permission.PermissionRulesRepository
import com.aharou.feature.agent.domain.session.MessageArchiveStore
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.backup.domain.BackupCrypto
import com.aharou.feature.backup.domain.BackupDecryptionException
import com.aharou.feature.backup.domain.BackupManager
import com.aharou.feature.backup.domain.BackupMetadata
import com.aharou.feature.backup.domain.BackupOptions
import com.aharou.feature.backup.domain.BackupSnapshot
import com.aharou.feature.backup.domain.ChatSessionDto
import com.aharou.feature.backup.domain.ImportPreview
import com.aharou.feature.backup.domain.ProviderConflict
import com.aharou.feature.backup.domain.ProviderConflictStrategy
import com.aharou.feature.backup.domain.ProviderDto
import com.aharou.feature.backup.domain.RemoteConnectionDto
import com.aharou.feature.backup.domain.RemoteMountDto
import com.aharou.feature.backup.domain.RestoreStats
import com.aharou.feature.backup.domain.TodoItemDto
import com.aharou.feature.backup.domain.WorkspaceBackupMeta
import com.aharou.feature.backup.domain.toMetadata
import com.aharou.feature.settings.data.local.dao.AIProviderDao
import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import com.aharou.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aharou.feature.settings.data.repository.AgentSoundSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aharou.feature.settings.data.repository.ScreenOnSettingsRepository
import com.aharou.feature.settings.data.repository.LogSettingsRepository
import com.aharou.feature.settings.data.repository.SyncSettingsRepository
import com.aharou.feature.settings.data.repository.ThemeSettingsRepository
import com.aharou.feature.settings.data.repository.VisionModelSettingsRepository
import com.aharou.feature.workspace.data.local.dao.RemoteConnectionDao
import com.aharou.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.aharou.feature.workspace.data.local.entity.RemoteMountEntity
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.RemoteProtocol
import com.aharou.feature.workspace.domain.model.Workspace
import com.aharou.feature.workspace.domain.model.WorkspaceType
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BackupManagerImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val aiProviderDao: AIProviderDao,
    private val remoteConnectionDao: RemoteConnectionDao,
    private val chatSessionDao: ChatSessionDao,
    private val agentMessageDao: AgentMessageDao,
    private val messageArchiveStore: MessageArchiveStore,
    private val todoItemDao: TodoItemDao,
    private val mcpConfigRepository: McpConfigRepository,
    private val mcpManager: McpManager,
    private val permissionRulesRepository: PermissionRulesRepository,
    private val themeSettingsRepository: ThemeSettingsRepository,
    private val keepaliveSettingsRepository: KeepaliveSettingsRepository,
    private val screenOnSettingsRepository: ScreenOnSettingsRepository,
    private val agentSoundSettingsRepository: AgentSoundSettingsRepository,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val logSettingsRepository: LogSettingsRepository,
    private val visionModelSettingsRepository: VisionModelSettingsRepository,
    private val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    private val syncSettingsRepository: SyncSettingsRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val database: AgentDatabase,
    private val restoreSettings: BackupRestoreSettings,
    private val pluginArchive: com.aharou.feature.plugin.runtime.PluginBackupArchiveService
) : BackupManager {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val importStaging = BackupImportStaging(context.cacheDir)
    private val importMutex = Mutex()
    private val rollbacksRecovered by lazy { BackupRestoreChanges.recoverPendingRollbacks(context.filesDir) }
    private lateinit var restoreChanges: BackupRestoreChanges
    private lateinit var restoreArchiveStore: MessageArchiveStore

    /** 记忆段（全局记忆 + 项目级记忆）的打包与还原，路径与覆盖留底规则见 [MemoryBackupSection]。 */
    private val memorySection = MemoryBackupSection(
        context = context,
        internalWorkspaces = { backupLocalWorkspaces().filter { it.type == WorkspaceType.INTERNAL } },
        resolveWorkspace = { name, mapping -> resolveWorkspaceForRestore(name, mapping) },
        writeRestoreStream = { target, stream -> restoreChanges.write(target, stream) },
        checkRestoreTarget = { restoreChanges.checkTarget(it) }
    )

    private fun currentSchemaVersion(): Int = AgentDatabase.SCHEMA_VERSION

    /** 本轮导入里「源设备密文解不开」的凭据条数；导入串行执行，结束时取用并清零。 */
    private val unreadableSecrets = java.util.concurrent.atomic.AtomicInteger(0)

    private fun appVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    override suspend fun export(
        password: CharArray?,
        options: BackupOptions,
        output: OutputStream,
        pluginIds: Set<String>
    ) {
        withContext(Dispatchers.IO) {
            rollbacksRecovered
            val pw = password?.takeIf { it.isNotEmpty() }
            val effectivePlugins = pluginIds.ifEmpty {
                if (options.appSettings) pluginArchive.eligibleExportPluginIds() else emptySet()
            }
            val sections = pluginArchive.prepareExport(effectivePlugins)
            try {
                if (pw == null) {
                    // 明文备份直连调用方输出流，省掉一次「落临时文件再拷回」的往返。
                    writeTarGz(output, options, sections)
                    return@withContext
                }
                val temp = createTempFile()
                try {
                    FileOutputStream(temp).buffered().use { writeTarGz(it, options, sections) }
                    FileInputStream(temp).buffered().use { input ->
                        BackupCrypto.encryptStream(input, output, pw)
                    }
                } finally {
                    temp.delete()
                }
            } finally {
                pluginArchive.cleanupExport(sections)
            }
        }
    }

    override suspend fun prepareImport(input: InputStream, password: CharArray?): File =
        withContext(Dispatchers.IO) { importStaging.prepare(input, password) }

    override suspend fun cleanupStaleStagingFiles() =
        withContext(Dispatchers.IO) {
            rollbacksRecovered
            importStaging.cleanupStale()
        }

    override suspend fun exportSession(sessionId: String, output: OutputStream) {
        withContext(Dispatchers.IO) {
            val session = chatSessionDao.getById(sessionId) ?: error("Session not found: $sessionId")
            val temp = createTempFile()
            try {
                FileOutputStream(temp).use { fos ->
                    GzipCompressorOutputStream(fos).use { gz ->
                        TarArchiveOutputStream(gz).use { tar ->
                            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                            writeMetadataEntry(tar, BackupMetadata(
                                schemaVersion = currentSchemaVersion(),
                                appVersion = appVersionName(),
                                createdAt = System.currentTimeMillis()
                            ))
                            writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                                writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), session.toDto()))
                            }
                            writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                                var lastTs = 0L
                                var lastId = ""
                                while (true) {
                                    val batch = agentMessageDao.getPageBySessionAfter(sessionId, lastTs, lastId, PAGE_SIZE)
                                    if (batch.isEmpty()) break
                                    messageArchiveStore.restoreAll(batch).forEach { writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), it.toDto())) }
                                    lastTs = batch.last().timestamp
                                    lastId = batch.last().id
                                }
                            }
                            writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                                var lastTs = 0L
                                var lastId = ""
                                while (true) {
                                    val batch = todoItemDao.getBySessionPageAfter(sessionId, lastTs, lastId, PAGE_SIZE)
                                    if (batch.isEmpty()) break
                                    batch.forEach { writer.writeLine(json.encodeToString(TodoItemDto.serializer(), it.toDto())) }
                                    lastTs = batch.last().createdAt
                                    lastId = batch.last().id
                                }
                            }
                        }
                    }
                }
                FileInputStream(temp).use { it.copyTo(output) }
            } finally {
                temp.delete()
            }
        }
    }

    override suspend fun import(
        input: InputStream,
        password: CharArray?,
        selectedWorkspaces: Set<String>?,
        providerConflict: ProviderConflictStrategy,
        sourceAlreadyDecrypted: Boolean
    ): Result<RestoreStats> {
        val pw = password?.takeIf { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            FileLogger.i(TAG, "导入备份开始（${if (pw != null) "加密" else "明文"}${if (selectedWorkspaces != null) "，勾选工作区=${selectedWorkspaces.size}个" else "，全量"}，供应商冲突处置=$providerConflict）")
            runCatching {
                importMutex.withLock {
                    rollbacksRecovered
                    val directory = restoreDirectory()
                    val changes = BackupRestoreChanges(directory)
                    val pluginTracker = PluginRestoreTracker(pluginArchive)
                    var committed = false
                    try {
                        unreadableSecrets.set(0)
                        val validatedPlugins = HashSet<String>()
                        val plan = openTar(input, pw).use { source ->
                            BackupRestorePlan.prepare(source, directory, json, ::checkVersion) { pluginId ->
                                if (validatedPlugins.add(pluginId)) pluginArchive.importTarget(pluginId) != null else true
                            }
                        }
                        pluginArchive.cleanupImport(validatedPlugins)
                        restoreChanges = changes
                        restoreArchiveStore = MessageArchiveStore(File(directory, "message-archive"))
                        val importContext = currentCoroutineContext()
                        val stats = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            database.withTransaction {
                                withContext(requireNotNull(importContext[kotlinx.coroutines.Job])) {
                                    val result = TarArchiveInputStream(plan.tarFile.inputStream().buffered()).use { tar ->
                                        restoreFromTar(tar, selectedWorkspaces, providerConflict, pluginTracker)
                                    }
                                    publishRestoredArchives()
                                    restoreSettings.apply(plan.metadata, changes)
                                    importContext.ensureActive()
                                    result.copy(secretsUnavailable = unreadableSecrets.getAndSet(0))
                                }
                            }.also {
                                committed = true
                                runCatching { changes.markCommitted() }
                                    .onFailure { FileLogger.w(TAG, "导入已提交，停用回滚清单失败", it) }
                            }
                        }
                        pluginTracker.finish(stats)
                        runCatching { workspaceRepository.refreshAfterBackupRestore() }
                            .onFailure { FileLogger.w(TAG, "导入已提交，刷新工作区失败", it) }
                        if (plan.metadata.mcpServers.isNotEmpty()) runCatching { mcpManager.reload() }
                            .onFailure { FileLogger.w(TAG, "导入已提交，重载 MCP 失败", it) }
                        stats
                    } catch (failure: Throwable) {
                        pluginTracker.cleanup()
                        if (!committed) changes.rollback(failure)
                        if (changes.rollbackFailed) FileLogger.e(TAG, "恢复补偿未完成，底稿保留：${directory.path}", failure)
                        throw failure
                    } finally {
                        if (!changes.rollbackFailed) directory.deleteRecursively()
                    }
                }
            }
            .onSuccess { FileLogger.i(TAG, "导入备份完成：$it") }
            .onFailure {
                FileLogger.e(TAG, "导入备份失败", it)
                if (it is CancellationException) throw it
            }
            .recoverCatching { e -> mapImportError(e, pw, sourceAlreadyDecrypted) }
        }
    }

    override suspend fun previewImport(input: InputStream, password: CharArray?, sourceAlreadyDecrypted: Boolean): Result<ImportPreview> {
        val pw = password?.takeIf { it.isNotEmpty() }
        return withContext(Dispatchers.IO) {
            FileLogger.i(TAG, "导入预览开始（${if (pw != null) "加密" else "明文"}）")
            runCatching {
                rollbacksRecovered
                openTar(input, pw).use { source ->
                    val directory = restoreDirectory()
                    try {
                        val metadata = BackupRestorePlan.prepare(source, directory, json, ::checkVersion).metadata
                        val existingIds = aiProviderDao.getAllProvidersOnce().map { it.id }.toSet()
                        val conflicts = metadata.providers.filter { it.id in existingIds }
                            .map { ProviderConflict(it.id, it.name) }
                        ImportPreview(metadata.workspaces, conflicts)
                    } finally { directory.deleteRecursively() }
                }
            }
            .onSuccess { FileLogger.i(TAG, "导入预览完成：${it.workspaces.size} 个工作区，${it.providerConflicts.size} 个供应商冲突") }
            .onFailure {
                FileLogger.e(TAG, "导入预览失败", it)
                if (it is CancellationException) throw it
            }
            .recoverCatching { e -> mapImportError(e, pw, sourceAlreadyDecrypted) }
        }
    }

    /** 把导入异常映射为用户可读的 IllegalArgumentException（解密异常原样抛出）。 */
    private fun mapImportError(e: Throwable, pw: CharArray?, sourceAlreadyDecrypted: Boolean): Nothing {
        when (e) {
            is CancellationException -> throw e
            is BackupDecryptionException -> throw e
            is IllegalStateException -> throw e
            else -> throw IllegalArgumentException(
                when {
                    // 来源是已解密的加密备份：口令已用过且解密成功，解析失败只可能是内容损坏，不能提示重输口令。
                    sourceAlreadyDecrypted -> context.getString(R.string.backup_content_corrupted)
                    pw != null -> context.getString(R.string.backup_error_password_or_corrupted)
                    else -> context.getString(R.string.backup_error_invalid_file)
                },
                e
            )
        }
    }

    /** 打开 tar 流：先按需解密到临时文件，再解压；调用方负责 [TarSource.close]。 */
    private fun openTar(input: InputStream, pw: CharArray?): TarSource {
        if (pw == null) {
            FileLogger.i(TAG, "明文备份：直接解压 tar.gz")
            val p = BufferedInputStream(input)
            val gz = GzipCompressorInputStream(p, true)
            return TarSource(TarArchiveInputStream(gz), null, gz)
        }
        FileLogger.i(TAG, "加密备份：先解密到临时文件")
        val temp = createTempFile()
        try {
            BufferedInputStream(input).use { src ->
                FileOutputStream(temp).buffered().use { dst -> BackupCrypto.decryptStream(src, dst, pw) }
            }
            val p = FileInputStream(temp).buffered()
            val gz = GzipCompressorInputStream(p, true)
            return TarSource(TarArchiveInputStream(gz), temp, gz)
        } catch (e: Throwable) {
            temp.delete()
            throw e
        }
    }

    // ── 导出辅助 ──────────────────────────────────────────────

    private suspend fun writeTarGz(
        output: OutputStream,
        options: BackupOptions,
        sections: List<com.aharou.feature.plugin.runtime.PluginBackupArchiveService.Section> = emptyList()
    ) {
        output.bufferedNonClosing().use { fos ->
            GzipCompressorOutputStream(fos).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                    writeMetadataEntry(tar, buildMetadata(options))
                    if (options.memoryAndSoul) {
                        memorySection.writeGlobalMemory(tar)
                    }
                    if (options.projectMemory) {
                        memorySection.writeProjectMemory(tar)
                    }
                    if (options.workspaceFiles) {
                        writeWorkspaceEntries(tar)
                    }
                    if (sections.isNotEmpty()) {
                        writePluginSections(sections, pluginArchive) { name, bytes ->
                            writeTarEntry(tar, name, bytes)
                        }
                    }
                    if (options.chatHistory) {
                        writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = chatSessionDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), it.toDto())) }
                                lastTs = batch.last().updatedAt
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = agentMessageDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                messageArchiveStore.restoreAll(batch).forEach { writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), it.toDto())) }
                                lastTs = batch.last().timestamp
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = todoItemDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(TodoItemDto.serializer(), it.toDto())) }
                                lastTs = batch.last().createdAt
                                lastId = batch.last().id
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun buildMetadata(options: BackupOptions): BackupMetadata = BackupMetadata(
        schemaVersion = currentSchemaVersion(),
        appVersion = appVersionName(),
        createdAt = System.currentTimeMillis(),
        providers = if (options.providers) aiProviderDao.getAllProvidersOnce().map { it.toDto() } else emptyList(),
        remoteConnections = if (options.remoteConnections) remoteConnectionDao.getAllConnectionsOnce().map { it.toDto() } else emptyList(),
        remoteMounts = if (options.remoteConnections) remoteConnectionDao.getAllMountsOnce().map { it.toDto() } else emptyList(),
        mcpServers = if (options.mcpServers) mcpConfigRepository.getGlobalServers() else emptyList(),
        globalPermissionRules = if (options.permissionRules) permissionRulesRepository.getGlobalRulesOnce() else emptyList(),
        themeMode = if (options.appSettings) themeSettingsRepository.snapshot() else null,
        themePresetId = if (options.appSettings) themeSettingsRepository.presetSnapshot() else null,
        dynamicColorEnabled = if (options.appSettings) themeSettingsRepository.dynamicColorSnapshot() else false,
        keepaliveEnabled = if (options.appSettings) keepaliveSettingsRepository.snapshot() else false,
        screenOnEnabled = if (options.appSettings) screenOnSettingsRepository.snapshot() else false,
        agentSoundEnabled = if (options.appSettings) agentSoundSettingsRepository.snapshot() else false,
        autoRemoveStaleModels = if (options.appSettings) generalSettingsRepository.autoRemoveStaleModelsSnapshot() else true,
        startupSessionMode = if (options.appSettings) generalSettingsRepository.startupSessionModeSnapshot() else null,
        firstByteTimeoutSec = if (options.appSettings) generalSettingsRepository.firstByteTimeoutSecSnapshot() else 300,
        streamIdleTimeoutSec = if (options.appSettings) generalSettingsRepository.streamIdleTimeoutSecSnapshot() else 0,
        maxNetworkRetries = if (options.appSettings) generalSettingsRepository.maxNetworkRetriesSnapshot() else 6,
        enterToSend = if (options.appSettings) generalSettingsRepository.enterToSendSnapshot() else false,
        compactionThresholdPercent = if (options.appSettings) generalSettingsRepository.compactionThresholdPercentSnapshot() else 90,
        softCompactionThresholdPercent = if (options.appSettings) generalSettingsRepository.softCompactionThresholdPercentSnapshot() else 55,
        sendFileMaxSizeMb = if (options.appSettings) generalSettingsRepository.sendFileMaxSizeMbSnapshot() else 100,
        deleteExternalWorkspaceSessions = if (options.appSettings) generalSettingsRepository.deleteExternalWorkspaceSessionsSnapshot() else false,
        logLevel = if (options.appSettings) logSettingsRepository.snapshot() else null,
        visionProviderId = if (options.appSettings) visionModelSettingsRepository.getVisionProviderId() else "",
        visionModel = if (options.appSettings) visionModelSettingsRepository.getVisionModel() else "",
        compactionProviderId = if (options.appSettings) compactionModelSettingsRepository.getCompactionProviderId() else "",
        compactionModel = if (options.appSettings) compactionModelSettingsRepository.getCompactionModel() else "",
        syncSettings = if (options.appSettings) syncSettingsRepository.snapshot() else null,
        workspaces = if (options.workspaceFiles) collectWorkspaceMetas() else emptyList(),
        includesAppSettings = options.appSettings
    )

    private fun writeMetadataEntry(tar: TarArchiveOutputStream, metadata: BackupMetadata) {
        val content = json.encodeToString(BackupMetadata.serializer(), metadata).toByteArray(Charsets.UTF_8)
        writeTarEntry(tar, FILE_METADATA, content)
    }

    private fun writeTarEntry(tar: TarArchiveOutputStream, name: String, content: ByteArray) {
        val entry = TarArchiveEntry(name).apply { size = content.size.toLong() }
        tar.putArchiveEntry(entry)
        tar.write(content)
        tar.closeArchiveEntry()
    }

    /**
     * 先将 jsonl 写入一个临时文件，获取确切的 [File.length] 设置 TarArchiveEntry.size，
     * 然后流式拷入 TarArchiveOutputStream，避免在 Header 中 size 设为 0 导致写入越界异常。
     */
    private suspend fun writeJsonlFileEntry(
        tar: TarArchiveOutputStream,
        entryName: String,
        block: suspend (JsonlWriter) -> Unit
    ) {
        val tmp = createTempFile()
        try {
            FileOutputStream(tmp).use { fos ->
                val writer = JsonlWriter(fos)
                block(writer)
                writer.flush()
            }
            val entry = TarArchiveEntry(entryName).apply { size = tmp.length() }
            tar.putArchiveEntry(entry)
            FileInputStream(tmp).use { fis -> fis.copyTo(tar) }
            tar.closeArchiveEntry()
        } finally {
            tmp.delete()
        }
    }

    // ── 工作区文件备份 ──────────────────────────────────────────

    /** 仅备份内部本地工作区；外部本地工作区是用户设备上的目录，不属于 App 私有数据，不纳入备份。 */
    private fun backupLocalWorkspaces(): List<Workspace> =
        workspaceRepository.workspaces.value.filter { it.type != WorkspaceType.EXTERNAL_LOCAL }

    /** 第一遍：统计每个本地工作区将备份的文件数（写 metadata 用）。 */
    private fun collectWorkspaceMetas(): List<WorkspaceBackupMeta> =
        backupLocalWorkspaces().mapNotNull { ws ->
            var count = 0
            walkWorkspaceFiles(ws) { _, _ -> count++ }
            if (count > 0) WorkspaceBackupMeta(ws.name, count) else null
        }

    /** 第二遍：把各本地工作区文件写入 tar（`workspaces/<name>/<相对路径>`）。 */
    private fun writeWorkspaceEntries(tar: TarArchiveOutputStream) {
        backupLocalWorkspaces().forEach { ws ->
            walkWorkspaceFiles(ws) { file, parts ->
                writeTarFileEntry(tar, "workspaces/${ws.name}/${parts.joinToString("/")}", file)
            }
        }
    }

    /**
     * 迭代遍历本地工作区（显式栈，避免深层目录栈溢出），按「.gitignore（锚定）+ 同步忽略清单」排除文件；
     * `.git` 目录强制包含（其内部不参与忽略判断）；符号链接跳过（防循环）。
     */
    private fun walkWorkspaceFiles(
        workspace: Workspace,
        onFile: (File, List<String>) -> Unit
    ) {
        val root = File(workspace.path)
        if (!root.isDirectory) return  // 远程工作区或不存在：本地无文件可备份
        val customIgnores = syncSettingsRepository.ignoredPatterns.value
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val gitignorePatterns = parseGitIgnore(File(root, ".gitignore"))

        // 显式栈做深度优先遍历：子项逆序入栈，出栈即原顺序，等价于原递归的先序遍历。
        val stack = java.util.ArrayDeque<Pair<File, List<String>>>()
        stack.addLast(root to emptyList())
        while (stack.isNotEmpty()) {
            val (f, parts) = stack.removeLast()
            if (parts.isNotEmpty()) {  // 根目录不做忽略/符号链接判断
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) continue
                if (parts.first() != ".git" &&
                    (customIgnores.any { it in parts } ||
                        GitIgnoreMatcher.isIgnored(gitignorePatterns, parts, anchored = true))
                ) {
                    continue
                }
            }
            if (f.isDirectory) {
                val children = f.listFiles() ?: continue
                for (c in children.reversedArray()) stack.addLast(c to (parts + c.name))
            } else {
                onFile(f, parts)
            }
        }
    }

    /** 解析工作区根 .gitignore：去空行/注释/结尾斜杠。 */
    private fun parseGitIgnore(file: File): List<String> =
        if (!file.isFile) emptyList()
        else file.readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.trim().removeSuffix("/") }

    // ── 导入辅助 ──────────────────────────────────────────────

    private suspend fun restoreFromTar(
        tar: TarArchiveInputStream,
        selectedWorkspaces: Set<String>?,
        providerConflict: ProviderConflictStrategy,
        pluginTracker: PluginRestoreTracker
    ): RestoreStats {
        val restoreMapping = mutableMapOf<String, Workspace>()
        var metadata: BackupMetadata? = null
        var stats = RestoreStats()
        var entry = tar.nextEntry
        while (entry != null) {
            when (entry.name) {
                FILE_LEGACY_SNAPSHOT -> {
                    val plain = tar.readBytes()
                    val snapshot = json.decodeFromString(BackupSnapshot.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(snapshot.schemaVersion)
                    return restoreLegacy(snapshot, providerConflict)
                }
                FILE_METADATA -> {
                    val plain = tar.readBytes()
                    metadata = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(metadata.schemaVersion)
                }
                FILE_SESSIONS -> {
                    val count = restoreJsonl(tar, ChatSessionDto.serializer()) { dtos ->
                        chatSessionDao.upsertAll(
                            dtos.map { dto ->
                                dto.copy(
                                    workspacePath = resolveSessionWorkspace(dto.workspacePath, restoreMapping)
                                ).toEntity()
                            }
                        )
                    }
                    FileLogger.i(TAG, "恢复会话 $count 条")
                    stats += RestoreStats(chatSessions = count)
                }
                FILE_MESSAGES -> {
                    val count = restoreJsonl(tar, AgentMessageDto.serializer()) { dtos ->
                        agentMessageDao.insertAll(dtos.map { prepareRestoredMessage(it.toEntity()) })
                    }
                    FileLogger.i(TAG, "恢复消息 $count 条")
                    stats += RestoreStats(agentMessages = count)
                }
                FILE_TODOS -> {
                    val count = restoreJsonl(tar, TodoItemDto.serializer()) { dtos ->
                        todoItemDao.upsertAll(dtos.map { it.toEntity() })
                    }
                    FileLogger.i(TAG, "恢复待办 $count 条")
                    stats += RestoreStats(todoItems = count)
                }
                else -> {
                    if (entry.name.startsWith(WORKSPACE_PREFIX)) {
                        stats += restoreWorkspaceEntry(tar, entry.name, selectedWorkspaces, restoreMapping)
                    } else if (entry.name.startsWith(PROJECT_MEMORY_PREFIX)) {
                        stats += memorySection.restoreProjectMemoryEntry(tar, entry, selectedWorkspaces, restoreMapping)
                    } else if (entry.name.startsWith(GLOBAL_MEMORY_PREFIX)) {
                        stats += memorySection.restoreGlobalMemoryEntry(tar, entry)
                    } else if (entry.name.startsWith(PLUGIN_ARCHIVE_PREFIX)) {
                        pluginTracker.restoreEntry(tar, entry)
                    }
                }
            }
            entry = tar.nextEntry
        }
        val meta = metadata ?: run {
            FileLogger.e(TAG, "导入失败：tar 中缺少 metadata.json")
            error(context.getString(R.string.backup_error_missing_metadata))
        }
        FileLogger.i(TAG, "tar 解析完成，开始还原元数据段")
        return stats + restoreMeta(meta, providerConflict)
    }

    /** 逐行解析 jsonl 条目，每 [PAGE_SIZE] 条回调一次批量插入；返回该文件的总条数。 */
    private suspend fun <T> restoreJsonl(tar: TarArchiveInputStream, serializer: KSerializer<T>, insert: suspend (List<T>) -> Unit): Int {
        return readBackupJsonl(tar, json, serializer, insert)
    }

    private fun checkVersion(schemaVersion: Int) {
        if (schemaVersion > currentSchemaVersion()) {
            error(context.getString(R.string.backup_error_db_version_too_new, schemaVersion, currentSchemaVersion()))
        }
    }

    /** 旧格式（单文件 snapshot.json 完整快照）还原。 */
    private suspend fun restoreLegacy(snapshot: BackupSnapshot, providerConflict: ProviderConflictStrategy): RestoreStats {
        val stats = restoreMeta(snapshot.toMetadata(), providerConflict)
        if (snapshot.chatSessions.isNotEmpty()) {
            // 按备份中的工作区路径逐个解析到目标工作区（不存在则自动创建空工作区），不再全部塞进当前工作区。
            val restoreMapping = mutableMapOf<String, Workspace>()
            chatSessionDao.upsertAll(
                snapshot.chatSessions.map {
                    it.copy(workspacePath = resolveSessionWorkspace(it.workspacePath, restoreMapping)).toEntity()
                }
            )
        }
        if (snapshot.agentMessages.isNotEmpty()) {
            agentMessageDao.insertAll(snapshot.agentMessages.map { prepareRestoredMessage(it.toEntity()) })
        }
        if (snapshot.todoItems.isNotEmpty()) {
            todoItemDao.upsertAll(snapshot.todoItems.map { it.toEntity() })
        }
        return stats + RestoreStats(
            chatSessions = snapshot.chatSessions.size,
            agentMessages = snapshot.agentMessages.size,
            todoItems = snapshot.todoItems.size
        )
    }

    /** 元数据段还原（小表 + 应用设置），新旧格式共用。 */
    /**
     * 把备份里的供应商写入本地：撞 id 时按用户选择保留本地 / 覆盖 / 各留一份。
     * [ProviderConflictStrategy.KEEP_BOTH] 会给备份来的冲突项换新 id 并加名字后缀，
     * 否则两条同 id 会互相覆盖。
     */
    private suspend fun insertProvidersWithConflictStrategy(
        providers: List<ProviderDto>,
        strategy: ProviderConflictStrategy
    ) {
        val existingIds = aiProviderDao.getAllProvidersOnce().map { it.id }.toSet()
        val toInsert = when (strategy) {
            ProviderConflictStrategy.OVERWRITE -> providers
            ProviderConflictStrategy.KEEP_LOCAL -> providers.filterNot { it.id in existingIds }
            ProviderConflictStrategy.KEEP_BOTH -> providers.map { p ->
                if (p.id in existingIds) {
                    p.copy(
                        id = UUID.randomUUID().toString(),
                        name = p.name + context.getString(R.string.backup_conflict_imported_suffix)
                    )
                } else {
                    p
                }
            }
        }
        if (toInsert.isNotEmpty()) {
            aiProviderDao.insertAllProviders(toInsert.map { it.toEntity() })
        }
        FileLogger.i(TAG, "供应商还原：备份 ${providers.size} 项，策略=$strategy，实际写入 ${toInsert.size} 项")
    }

    private suspend fun restoreMeta(
        meta: BackupMetadata,
        providerConflict: ProviderConflictStrategy = ProviderConflictStrategy.OVERWRITE
    ): RestoreStats {
        FileLogger.i(
            TAG,
            "还原元数据：providers=${meta.providers.size} remoteConnections=${meta.remoteConnections.size} remoteMounts=${meta.remoteMounts.size} " +
                "mcpServers=${meta.mcpServers.size} permissionRules=${meta.globalPermissionRules.size} syncSettings=${meta.syncSettings != null}"
        )
        if (meta.providers.isNotEmpty()) {
            insertProvidersWithConflictStrategy(meta.providers, providerConflict)
        }
        if (meta.remoteConnections.isNotEmpty()) {
            remoteConnectionDao.insertAllConnections(meta.remoteConnections.mapNotNull { it.toEntity() })
        }
        if (meta.remoteMounts.isNotEmpty()) {
            // 指向已移除协议（旧版本的本地通道）的挂载一并跳过，避免外键约束失败。
            val connectionIds = remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet()
            remoteConnectionDao.insertAllMounts(
                meta.remoteMounts.map { it.toEntity() }.filter { it.connectionId in connectionIds }
            )
        }

        return RestoreStats(
            providers = meta.providers.size,
            remoteConnections = meta.remoteConnections.size,
            remoteMounts = meta.remoteMounts.size,
            mcpServers = meta.mcpServers.size,
            globalPermissionRules = meta.globalPermissionRules.size,
            appSettingsRestored = meta.includesAppSettings
        )
    }

    /**
     * 还原单个工作区文件条目：`workspaces/<name>/<相对路径>`。
     * 仅处理勾选的工作区（[selectedWorkspaces] 非 null 时），且只允许写入内部工作区；本地无同名工作区时自动创建，
     * 避免新设备/重装后导入的工作区文件因找不到目标而丢失。
     */
    private suspend fun restoreWorkspaceEntry(
        tar: TarArchiveInputStream,
        entryName: String,
        selectedWorkspaces: Set<String>?,
        restoreMapping: MutableMap<String, Workspace>
    ): RestoreStats {
        val segments = entryName.split("/", limit = 3)
        if (segments.size != 3) return RestoreStats()
        val wsName = segments[1]
        if (selectedWorkspaces != null && wsName !in selectedWorkspaces) return RestoreStats()

        val ws = resolveWorkspaceForRestore(wsName, restoreMapping) ?: return RestoreStats()

        val wsDir = File(ws.path)
        if (!isPathInsideWorkspace(wsDir, segments[2])) return RestoreStats()
        val target = File(wsDir, segments[2])
        restoreChanges.write(target, tar)
        FileLogger.i(TAG, "恢复工作区文件：${ws.name}/${segments[2]}")
        return RestoreStats(workspaceFiles = 1)
    }

    /**
     * 按备份中的工作区名解析到目标工作区：优先复用本轮导入已解析的映射，其次复用本地同名内部工作区，
     * 都不存在则自动创建一个空内部工作区。工作区文件条目与会话共用同一映射，保证两者落到同一个工作区。
     */
    private suspend fun resolveWorkspaceForRestore(
        wsName: String,
        restoreMapping: MutableMap<String, Workspace>
    ): Workspace? {
        restoreMapping[wsName]?.let { return it }
        val reservedNames = restoreMapping.values.map { it.name }.toSet()
        val existing = workspaceRepository.workspaces.value.firstOrNull {
            it.name == wsName && it.type == WorkspaceType.INTERNAL && it.name !in reservedNames
        }
        val resolved = existing ?: run {
            val occupied = workspaceRepository.workspaces.value.map { it.name }.toSet() + reservedNames
            val targetName = WorkspaceRepository.uniqueName(wsName, occupied)
            workspaceRepository.planLocalBackupWorkspace(targetName, reservedNames).also {
                restoreChanges.ensureDirectory(File(it.path))
            }
        }
        restoreChanges.ensureDirectory(File(resolved.path))
        restoreMapping[wsName] = resolved
        FileLogger.i(TAG, "导入会话目标工作区：${resolved.name} -> ${resolved.path}")
        return resolved
    }

    /**
     * 解析某会话在备份中的原始工作区路径到目标设备的工作区：
     * 1. 现有工作区路径与备份一致（同设备重装场景，内部/外部本地都能对上）直接复用；
     * 2. 否则按路径末段当作工作区名，经 [resolveWorkspaceForRestore] 复用同名内部工作区或自动创建空工作区；
     * 3. 路径为空或解析失败（如无法创建）时兜底回当前工作区。
     */
    private suspend fun resolveSessionWorkspace(
        backupWorkspacePath: String,
        restoreMapping: MutableMap<String, Workspace>
    ): String {
        val name = backupWorkspacePath.trimEnd('/').substringAfterLast('/').ifBlank { "default" }
        return requireNotNull(resolveWorkspaceForRestore(name, restoreMapping)).path
    }

    /** 防路径穿越：工作区必须是本地目录，且相对路径规范化后仍位于其内。 */
    private fun isPathInsideWorkspace(wsDir: File, relPath: String): Boolean {
        if (!wsDir.isDirectory) return false
        val root = wsDir.canonicalPath
        val target = File(wsDir, relPath).canonicalPath
        return target == root || target.startsWith(root + File.separator)
    }

    private fun createTempFile(): File = File.createTempFile("backup", ".tmp", context.cacheDir)

    private fun restoreDirectory(): File = File(context.filesDir, ".backup-restore-${UUID.randomUUID()}").apply {
        check(mkdir()) { "Cannot create restore staging" }
    }

    private suspend fun prepareRestoredMessage(entity: AgentMessageEntity): AgentMessageEntity {
        return restoreArchiveStore.prepareForStorage(entity)
    }

    private suspend fun publishRestoredArchives() {
        val root = File(restoreChanges.directory, "message-archive")
        if (root.isDirectory) root.walkTopDown().filter { it.isFile }.forEach { file ->
            restoreChanges.write(File(File(context.filesDir, "message-archive"), file.relativeTo(root).path), file)
        }
    }

    /**
     * 导入时的凭据字段处理。
     *
     * 新备份里存的是源设备密文：本机 Keystore 能解开就原样保留（同机恢复），
     * 解不开说明来自别的设备，只能留空让用户重填——绝不能再套一层加密把密文当明文存进去。
     * 旧备份（以及更早的明文库）里是没有前缀的明文，加密后落库。
     */
    private fun restoreSecret(value: String?): String {
        val raw = value.orEmpty()
        // 旧备份（以及更早的明文库）里是没有前缀的明文：按本机密钥加密后落库。
        if (!KeystoreCipher.isEncryptedString(raw)) return KeystoreCipher.encryptString(raw)
        // 同机恢复能解开，直接保留原密文，不再套一层。
        if (KeystoreCipher.decryptString(raw).isNotEmpty()) return raw
        // 换设备恢复时解不开：留空待重填，并计数供导入结果提示，否则用户只看到「未填写 API Key」。
        unreadableSecrets.incrementAndGet()
        FileLogger.w(TAG, "备份里的凭据密文无法用本机密钥解开（换设备恢复），已留空待用户重新填写")
        return ""
    }

    // ── Entity ↔ DTO 转换 ──────────────────────────────────────

    private fun AIProviderEntity.toDto() = ProviderDto(
        id = id, name = name, type = type,
        // 导出不再解密：备份包里只留本机密文，否则 tar 中的明文凭据一旦外流即等于全部密钥泄露。
        // 代价是换机恢复时这些密文解不开（Keystore 与设备绑定），导入侧会留空待重填。
        apiKey = apiKey, baseUrl = baseUrl, defaultModel = defaultModel, models = models,
        selectedModel = selectedModel, isEnabled = isEnabled, useFullUrl = useFullUrl,
        useResponseApi = useResponseApi, useResponseWebSocket = useResponseWebSocket,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints, openaiChatCacheKey = openaiChatCacheKey,
        dashboardScriptPath = dashboardScriptPath, dashboardRefreshInterval = dashboardRefreshInterval,
        sortOrder = sortOrder, multiKeyEnabled = multiKeyEnabled, apiKeys = apiKeys,
        keyRotationStrategy = keyRotationStrategy, keyFailoverThreshold = keyFailoverThreshold,
        keyCooldownMinutes = keyCooldownMinutes, scriptParams = scriptParams,
        keySwitchStatusCodes = keySwitchStatusCodes, customIcon = customIcon,
        maxConcurrentRequests = maxConcurrentRequests
    )

    private fun ProviderDto.toEntity() = AIProviderEntity(
        id = id, name = name, type = type, apiKey = restoreSecret(apiKey), baseUrl = baseUrl,
        defaultModel = defaultModel, models = models, selectedModel = selectedModel,
        isEnabled = isEnabled, useFullUrl = useFullUrl, useResponseApi = useResponseApi,
        useResponseWebSocket = useResponseWebSocket ?: false,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints ?: true,
        openaiChatCacheKey = openaiChatCacheKey ?: false,
        dashboardScriptPath = dashboardScriptPath ?: "",
        dashboardRefreshInterval = dashboardRefreshInterval ?: 5,
        sortOrder = sortOrder ?: 0, multiKeyEnabled = multiKeyEnabled ?: false,
        apiKeys = restoreSecret(apiKeys), keyRotationStrategy = keyRotationStrategy ?: "SEQUENTIAL",
        keyFailoverThreshold = keyFailoverThreshold ?: 2, keyCooldownMinutes = keyCooldownMinutes ?: 5,
        scriptParams = restoreSecret(scriptParams), keySwitchStatusCodes = keySwitchStatusCodes ?: "",
        customIcon = customIcon ?: "", maxConcurrentRequests = (maxConcurrentRequests ?: 0).coerceAtLeast(0)
    )

    private fun RemoteConnectionEntity.toDto() = RemoteConnectionDto(
        id, name, protocol.name, host, port, username, authType,
        authData, passphrase,
        sortOrder
    )

    /** 旧备份可能含已移除的协议（本地通道），此类记录跳过不恢复。 */
    private fun RemoteConnectionDto.toEntity(): RemoteConnectionEntity? {
        val parsed = runCatching { RemoteProtocol.valueOf(protocol) }.getOrNull() ?: return null
        return RemoteConnectionEntity(
            id, name, parsed, host, port, username, authType,
            // 忽略大小写：旧版本导出的备份里 authType 可能是 PASSWORD/PRIVATE_KEY。
            // PASSWORD 存的是密文（见 SecretEncryptionMigrator）；私钥 PEM 本来就不加密，保持原样。
            if (authType.equals("PASSWORD", ignoreCase = true)) restoreSecret(authData) else authData,
            passphrase?.let { restoreSecret(it) },
            sortOrder = sortOrder ?: 0
        )
    }

    private fun RemoteMountEntity.toDto() = RemoteMountDto(id, connectionId, remotePath, localMountPath, isActive, autoConnect)
    private fun RemoteMountDto.toEntity() = RemoteMountEntity(id, connectionId, remotePath, localMountPath, isActive, autoConnect)

    private fun ChatSessionEntity.toDto() = ChatSessionDto(
        id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
        mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, providerId = providerId,
        model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType, fastMode = fastMode
    )

    private fun ChatSessionDto.toEntity() = ChatSessionEntity(
        id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
        mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, providerId = providerId,
        model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType, fastMode = fastMode
    )

    private fun AgentMessageEntity.toDto() = AgentMessageDto(
        id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
        isError, reasoning, signature, attachmentsJson, isCompacted, isContextSummary, isCompactionMarker,
        thinkingBlocksJson, isContextExcluded, compactedBySummaryId,
        error, variantGroupId, variantIndex
    )

    private fun AgentMessageDto.toEntity(): AgentMessageEntity {
        val summary = isContextSummary || (role == "ASSISTANT" && content.startsWith(
            com.aharou.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
        ))
        val excluded = isContextExcluded || (
            isCompacted && !summary && !isCompactionMarker && role == "ASSISTANT" &&
                toolCallsJson == null && compactedBySummaryId == null && isLegacyUsageTable(content)
        )
        return AgentMessageEntity(
            id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
            isError, reasoning, signature, attachmentsJson, isCompacted && !excluded, summary, isCompactionMarker,
            thinkingBlocksJson = thinkingBlocksJson,
            isContextExcluded = excluded,
            compactedBySummaryId = if (excluded) null else compactedBySummaryId,
            error = error,
            variantGroupId = variantGroupId,
            variantIndex = variantIndex
        )
    }

    private fun isLegacyUsageTable(content: String): Boolean {
        val lines = content.split('\n')
        if (lines.size != 7 || lines[0] != "| 项目 | 今日 | 累计 |" || lines[1] != "|---|---|---|") {
            return false
        }
        val labels = listOf("调用次数", "输入 tokens", "输出 tokens", "缓存命中 tokens", "预估费用")
        return labels.indices.all { index ->
            val line = lines[index + 2]
            line.startsWith("| ${labels[index]} | ") && line.endsWith(" |") &&
                line.count { it == '|' } == 4 && line.split('|').let { columns ->
                    columns[2].startsWith(" ") && columns[2].endsWith(" ") &&
                        columns[3].startsWith(" ") && columns[3].endsWith(" ")
                }
        }
    }

    private fun TodoItemEntity.toDto() = TodoItemDto(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
    private fun TodoItemDto.toEntity() = TodoItemEntity(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)

    private companion object {
        const val TAG = "BackupManager"
        const val PAGE_SIZE = 500
        const val FILE_METADATA = "metadata.json"
        const val FILE_SESSIONS = "chatSessions.jsonl"
        const val FILE_MESSAGES = "messages.jsonl"
        const val FILE_TODOS = "todoItems.jsonl"
        const val FILE_LEGACY_SNAPSHOT = "snapshot.json"
        const val WORKSPACE_PREFIX = "workspaces/"
    }
}
