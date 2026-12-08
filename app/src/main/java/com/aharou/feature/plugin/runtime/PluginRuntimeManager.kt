package com.aharou.feature.plugin.runtime

import com.aharou.core.util.FileLogger
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.LinuxContainerEngine
import com.aharou.feature.plugin.domain.PluginHostApiOrigin
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginHostPaths
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.PluginRuntime
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.plugin.overlay.PluginOverlayManager
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 插件运行时容器的环境状态：未安装、已安装但未初始化、已就绪。 */
enum class PluginRuntimeStatus {
    NOT_INSTALLED,
    NOT_INITIALIZED,
    READY
}

/**
 * 单个插件运行时进程的只读快照。
 *
 * [running] 以进程条目是否注册为准：进程退出时 transport 会回调移除条目，[closePlugin] 也会移除，
 * 所以它表示「运行时是否已加载」；transport 没有暴露 OS 进程存活探测，这里也不另外去猜。
 * [lastError] 只保留最近一次调用失败的信息，调用成功或关闭进程后清空。
 */
data class PluginRuntimeProcessStatus(
    val pluginId: String,
    val version: String,
    val running: Boolean,
    val resident: Boolean,
    val lastUsedAt: Long?,
    val lastError: String?
)

/** 最近一次失败；版本用于进程条目已经不存在时仍能填出快照。 */
private data class PluginRuntimeFailure(val version: String, val message: String)

/**
 * 插件运行时的宿主门面：按插件版本管理容器内进程，把工具/hook 调用转成 JSON-RPC。
 *
 * 进程在本地容器中运行（SSH 模式下同样在手机端），cwd 是插件自己的安装目录，
 * 因此可以直接读取包内文件、`node_modules` 或虚拟环境。插件主动发来的 host API
 * 请求交给 [PluginHostApiDispatcher]，与页面桥共用同一套方法与文件限制。
 */
@Singleton
class PluginRuntimeManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pluginManager: PluginManager,
    private val installer: ContainerInstaller,
    private val engine: LinuxContainerEngine,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val fileAccess: FileAccessProvider,
    private val homeResolver: PathHomeResolver,
    private val workspaceRepository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder,
    private val eventBus: PluginEventBus,
    private val overlayManager: PluginOverlayManager,
    private val hostApiDispatcher: PluginHostApiDispatcher
) {

    private class Entry(
        val pluginId: String,
        val key: String,
        val version: String,
        val transport: PluginProcessTransport,
        var lastUsed: Long,
        var resident: Boolean
    ) {
        /** 启动阶段就失败时不算「运行中」；下一次调用成功会复位。 */
        var startFailed: Boolean = false
    }

    private val processes = ConcurrentHashMap<String, Entry>()
    private val failures = ConcurrentHashMap<String, PluginRuntimeFailure>()

    private val _processStatuses = MutableStateFlow<Map<String, PluginRuntimeProcessStatus>>(emptyMap())

    /** 各插件运行时进程的只读状态，进程建立、失败、退出或关闭后更新。 */
    val processStatuses: StateFlow<Map<String, PluginRuntimeProcessStatus>> = _processStatuses.asStateFlow()

    /** 打开中的面板给进程打的租约计数，键与 [processes] 一致：`<插件ID>@<版本>`。 */
    private val leases = ConcurrentHashMap<String, Int>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        overlayManager.setEventSink { pluginId, overlayId, payload ->
            scope.launch {
                val plugin = pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
                    ?: return@launch
                val runtime = plugin.content.runtime ?: return@launch
                runCatching {
                    invoke(
                        pluginId = pluginId,
                        version = plugin.record.version,
                        runtime = runtime,
                        handler = "overlay.message",
                        args = buildJsonObject {
                            put("overlayId", overlayId)
                            put("payload", payload)
                        },
                        method = "ui.invoke",
                        timeoutMs = OVERLAY_MESSAGE_TIMEOUT_MS
                    )
                }.onFailure {
                    FileLogger.w(TAG, "overlay message failed: $pluginId", it)
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(IDLE_CHECK_MS)
                pruneIdle()
            }
        }
    }

    suspend fun invoke(
        pluginId: String,
        version: String,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject,
        method: String = "tool.invoke",
        timeoutMs: Long = TOOL_TIMEOUT_MS
    ): JsonElement {
        requireActive(pluginId)
        val entry = getOrCreate(pluginId, version, runtime)
        if (!isActive(pluginId)) {
            synchronized(processes) { processes.remove(entry.key, entry) }
            entry.transport.close()
            throw PluginProcessException("PLUGIN_INACTIVE", "[$pluginId] 插件已停用或卸载")
        }
        entry.lastUsed = System.currentTimeMillis()
        return try {
            val result = entry.transport.request(
                method = method,
                params = buildJsonObject {
                    put("handler", handler)
                    put("args", args)
                },
                timeoutMs = timeoutMs
            )
            entry.startFailed = false
            failures.remove(pluginId)
            publishStatuses()
            result
        } catch (e: PluginProcessException) {
            if (e.code in START_FAILURE_CODES) entry.startFailed = true
            failures[pluginId] = PluginRuntimeFailure(
                version = version,
                message = (e.message ?: e.code).take(MAX_ERROR_CHARS)
            )
            if (e.code == "PLUGIN_EXITED" || (e.code == "PLUGIN_TIMEOUT" && !entry.resident)) {
                synchronized(processes) { processes.remove(entry.key, entry) }
                entry.transport.close()
            }
            publishStatuses()
            throw e
        }
    }

    /**
     * 通过二进制 IPC 通道开启流式调用，逐块交付插件推送的数据。
     * 通道未就绪（插件没发 `ipc.ready`、建连或握手失败）时抛 `PLUGIN_IPC_UNAVAILABLE`，
     * 调用方按 `shouldFallBackToHistory` 退回历史分页，不重试。
     */
    fun openBinaryStream(
        pluginId: String,
        version: String,
        runtime: PluginRuntime,
        handler: String,
        args: JsonObject = JsonObject(emptyMap()),
        payload: ByteArray = BinaryFrame.EMPTY_BYTES,
        method: String = BACKEND_INVOKE_METHOD,
        timeoutMs: Long = TOOL_TIMEOUT_MS
    ): Flow<BinaryStreamChunk> = flow {
        requireActive(pluginId)
        val entry = getOrCreate(pluginId, version, runtime)
        if (!isActive(pluginId)) {
            synchronized(processes) { processes.remove(entry.key, entry) }
            entry.transport.close()
            throw PluginProcessException("PLUGIN_INACTIVE", "[$pluginId] 插件已停用或卸载")
        }
        entry.lastUsed = System.currentTimeMillis()
        val metaParams = buildJsonObject {
            put("handler", handler)
            put("args", args)
        }
        try {
            emitAll(
                entry.transport.openBinaryStream(
                    method = method,
                    metaParams = metaParams,
                    payload = payload,
                    timeoutMs = timeoutMs
                )
            )
        } catch (e: PluginProcessException) {
            if (e.code == "PLUGIN_EXITED" || (e.code == "PLUGIN_TIMEOUT" && !entry.resident)) {
                synchronized(processes) { processes.remove(entry.key, entry) }
                entry.transport.close()
            }
            throw e
        }
    }

    /** 插件版本替换后关闭旧版本进程，避免 resident 旧进程永远不回收。 */    fun closeOtherVersions(pluginId: String, currentVersion: String) {
        val keepKey = "$pluginId@$currentVersion"
        synchronized(processes) {
            processes.entries
                .filter { (key, entry) -> entry.pluginId == pluginId && key != keepKey }
                .forEach { (key, entry) ->
                    processes.remove(key, entry)
                    entry.transport.close()
                }
        }
        publishStatuses()
    }

    /**
     * 面板等长驻界面打开期间给进程加一层租约。
     *
     * 没有租约时最后一次调用过去 10 分钟就会连 handler 带 action 表一起被收走，
     * 用户再点按钮只会得到 HANDLER_NOT_FOUND。返回的函数释放这一份租约，可重复调用。
     */
    fun acquireLease(pluginId: String, version: String): () -> Unit {
        val key = leaseKey(pluginId, version)
        leases.compute(key) { _, count -> (count ?: 0) + 1 }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                leases.compute(key) { _, count ->
                    val next = (count ?: 1) - 1
                    if (next > 0) next else null
                }
            }
        }
    }

    /** 插件停用、卸载或版本替换时关闭它的进程。 */
    fun closePlugin(pluginId: String) {
        synchronized(processes) {
            processes.entries
                .filter { (_, entry) -> entry.pluginId == pluginId }
                .forEach { (key, entry) ->
                    processes.remove(key, entry)
                    entry.transport.close()
                }
        }
        failures.remove(pluginId)
        publishStatuses()
    }

    private suspend fun getOrCreate(pluginId: String, version: String, runtime: PluginRuntime): Entry {
        val key = "$pluginId@$version"
        processes[key]?.let { entry ->
            entry.resident = runtime.resident
            publishStatuses()
            return entry
        }
        val profile = runtimeProfile()
        engine.notReadyHintFor(profile)?.let {
            throw PluginProcessException("PLUGIN_RUNTIME_UNAVAILABLE", it)
        }
        val dataDir = dataDirectory(pluginId)
        val wsRoot = workspaceRoot()
        // 上面的挂起调用期间可能已有并发调用创建了同一版本的进程。
        processes[key]?.let { entry ->
            entry.resident = runtime.resident
            publishStatuses()
            return entry
        }
        var createdEntry: Entry? = null
        val ipc = createIpcConfig(pluginId)
        val transport = PluginProcessTransport(
            pluginId = pluginId,
            engine = engine,
            profile = profile,
            workingDir = containerDir(runtime.installDir),
            program = runtime.command.firstOrNull()
                ?: throw PluginProcessException("PLUGIN_COMMAND_MISSING", "[$pluginId] 运行时没有启动命令"),
            programArgs = runtime.command.drop(1),
            extraEnv = buildMap {
                put("AICODE_PLUGIN_ID", pluginId)
                put("AICODE_PLUGIN_VERSION", version)
                put("AICODE_DATA_DIR", dataDir)
                put("AICODE_WORKSPACE", wsRoot)
                if (ipc != null) {
                    put("AICODE_IPC_SOCKET", ipc.containerSockPath)
                    put("AICODE_IPC_TOKEN", ipc.token)
                }
                // Operit 转换来的插件入口会 require 这个 shim 才能拿到 Tools.*；
                // 拿不到就根本没接上，所以只要落盘成功就必须带出去。
                operitShimPath()?.let { put("AHAROU_OPERIT_SHIM", it) }
            },
            onRequest = { method, params -> hostRequest(pluginId, runtime, method, params) },
            onNotification = { method, params -> handleNotification(pluginId, method, params) },
            onExit = {
                createdEntry?.let { entry ->
                    synchronized(processes) { processes.remove(key, entry) }
                }
                publishStatuses()
            },
            closeOnTimeout = !runtime.resident,
            ipcSocketFile = ipc?.hostSockFile,
            ipcToken = ipc?.token,
            onBinaryRequest = { request -> binaryHostRequest(pluginId, runtime, request) }
        )
        val entry = Entry(pluginId, key, version, transport, System.currentTimeMillis(), runtime.resident)
        createdEntry = entry
        val existing = synchronized(processes) { processes.putIfAbsent(key, entry) }
        if (existing != null) {
            transport.close()
            publishStatuses()
            return existing
        }
        publishStatuses()
        return entry
    }

    private suspend fun hostRequest(
        pluginId: String,
        runtime: PluginRuntime,
        method: String,
        params: JsonObject
    ): JsonElement = try {
        hostApiDispatcher.dispatch(
            pluginId = pluginId,
            method = method,
            params = params,
            origin = PluginHostApiOrigin.PROCESS,
            workspaceRoot = ::workspaceRoot,
            modelOrigin = PROCESS_ORIGIN
        )
    } catch (e: PluginHostException) {
        // 进程通道只认 PluginProcessException，其余错误会被 transport 归成 HOST_ERROR。
        throw PluginProcessException(e.code, e.message)
    }

    /**
     * 插件经二进制通道发来的 host 请求。结果按上游约定包成 `{"result": …}`；
     * 超过单帧上限时改走 payload（meta 标 `encoding=json`），避免把大结果塞进帧元数据。
     */
    private suspend fun binaryHostRequest(
        pluginId: String,
        runtime: PluginRuntime,
        request: BinaryIncomingRequest
    ): BinaryResult {
        val params = (request.meta["args"] as? JsonObject)
            ?: (request.meta["params"] as? JsonObject)
            ?: request.meta
        val result = hostRequest(pluginId, runtime, request.method, params)
        val wrapped = buildJsonObject { put("result", result) }
        return if (wrapped.toString().toByteArray(Charsets.UTF_8).size <= PluginBinaryCodec.DEFAULT_CHUNK_BYTES) {
            BinaryResult(meta = wrapped)
        } else {
            BinaryResult(
                meta = buildJsonObject { put("encoding", "json") },
                payload = result.toString().toByteArray(Charsets.UTF_8)
            )
        }
    }

    /**
     * 为一次进程启动生成 IPC socket 路径与握手 token：socket 由插件在容器内 bind，
     * 宿主连同一份文件（`.aharou` 是绑定挂载）。Unix socket 路径有 108 字节上限，
     * 这里按 100 字节保守校验，超了就不建二进制通道，进程仍走 NDJSON。
     */
    internal fun createIpcConfig(pluginId: String): IpcConfig? {
        val ipcDir = File(installer.aharouDir, IPC_DIR)
        if (!ipcDir.isDirectory && !ipcDir.mkdirs() && !ipcDir.isDirectory) {
            FileLogger.w(TAG, "[$pluginId] 无法创建 IPC 目录，回退 NDJSON: ${ipcDir.absolutePath}")
            return null
        }
        val hostSockFile = File(ipcDir, randomHex(4) + ".sock")
        if (hostSockFile.absolutePath.toByteArray(Charsets.UTF_8).size > MAX_UNIX_SOCKET_PATH_BYTES) {
            FileLogger.w(
                TAG,
                "[$pluginId] IPC socket 路径超过 $MAX_UNIX_SOCKET_PATH_BYTES 字节，回退 NDJSON: ${hostSockFile.absolutePath}"
            )
            return null
        }
        return IpcConfig(
            hostSockFile = hostSockFile,
            containerSockPath = installer.containerPathFor(hostSockFile),
            token = randomHex(IPC_TOKEN_BYTES)
        )
    }

    internal data class IpcConfig(
        val hostSockFile: File,
        val containerSockPath: String,
        val token: String
    )

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { ipcRandom.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun isActive(pluginId: String): Boolean {
        pluginManager.ensureLoaded()
        return pluginManager.plugins.value.any { it.id == pluginId && it.isActive }
    }

    private fun requireActive(pluginId: String) {
        if (!isActive(pluginId)) {
            throw PluginProcessException("PLUGIN_INACTIVE", "[$pluginId] 插件已停用或卸载")
        }
    }

    /**
     * 当前插件运行时容器的环境状态。插件进程始终跑在本地容器，SSH 模式下也取默认本地容器，
     * 因此这里按 [runtimeProfile] 判断，而不是跟随当前执行后端。
     */
    suspend fun runtimeStatus(): PluginRuntimeStatus {
        val profile = runtimeProfile()
        return when {
            !installer.isInstalledFor(profile) -> PluginRuntimeStatus.NOT_INSTALLED
            !engine.isProvisionedFor(profile) -> PluginRuntimeStatus.NOT_INITIALIZED
            else -> PluginRuntimeStatus.READY
        }
    }

    private fun handleNotification(pluginId: String, method: String, params: JsonObject) {
        if (method != "plugin.event") {
            FileLogger.d(TAG, "[$pluginId] 忽略插件通知: $method")
            return
        }
        eventBus.publish(pluginId, params)
    }

    /** 本地默认容器；SSH 模式下插件进程仍跑在手机端，与 MCP stdio 一致。 */
    private suspend fun runtimeProfile(): ContainerProfile {
        val id = containerSettingsRepository.defaultContainerIdFlow.first()
        val profiles = containerSettingsRepository.customProfilesFlow.first()
        return profiles.firstOrNull { it.id == id && it.mode == ExecutionMode.LOCAL_PROOT }
            ?: ContainerProfile.BUILTIN_ALPINE
    }

    /** 宿主文件路径映射到容器内路径：插件目录由 `.aharou` 绑定挂载到 `/root/.aharou`。 */
    private fun containerDir(file: File): String = installer.containerPathFor(file)

    /**
     * 插件数据目录在当前执行环境中的真实路径，并确保目录存在。本地落在
     * `/…/.aharou/plugins/data/<id>`（与宿主 `aharouDir/plugins/data/<id>` 同一份），远程落在服务器同名路径。
     */
    private suspend fun dataDirectory(pluginId: String): String {
        val path = PluginHostPaths.dataRoot(homeResolver, pluginId)
        fileAccess.mkdirs(path)
        return path
    }

    /** 当前工作区在插件可见路径空间里的根：远程用远端绝对路径，本地用容器内 `$HOME/workspace`。 */
    private fun workspaceRoot(): String =
        if (executionModeHolder.currentMode() == ExecutionMode.REMOTE_SSH) {
            workspaceRepository.currentPath()
        } else {
            homeResolver.home().trimEnd('/') + "/workspace"
        }

    private fun pruneIdle() {
        val now = System.currentTimeMillis()
        var removed = false
        synchronized(processes) {
            processes.entries
                .filter {
                    !it.value.resident &&
                        !it.value.transport.isBusy &&
                        (leases[it.key] ?: 0) <= 0 &&
                        now - it.value.lastUsed > IDLE_TIMEOUT_MS
                }
                .forEach { (key, entry) ->
                    processes.remove(key, entry)
                    entry.transport.close()
                    removed = true
                }
        }
        if (removed) publishStatuses()
    }

    /** 由进程表与最近失败拼出只读快照；进程已不在的插件靠 [failures] 保留最后一次错误。 */
    private fun publishStatuses() {
        val snapshot = LinkedHashMap<String, PluginRuntimeProcessStatus>()
        processes.values.forEach { entry ->
            snapshot[entry.pluginId] = PluginRuntimeProcessStatus(
                pluginId = entry.pluginId,
                version = entry.version,
                running = !entry.startFailed,
                resident = entry.resident,
                lastUsedAt = entry.lastUsed,
                lastError = failures[entry.pluginId]?.message
            )
        }
        failures.forEach { (pluginId, failure) ->
            if (!snapshot.containsKey(pluginId)) {
                snapshot[pluginId] = PluginRuntimeProcessStatus(
                    pluginId = pluginId,
                    version = failure.version,
                    running = false,
                    resident = false,
                    lastUsedAt = null,
                    lastError = failure.message
                )
            }
        }
        _processStatuses.value = snapshot
    }

    private fun leaseKey(pluginId: String, version: String): String = "$pluginId@$version"

    /**
     * 把 Operit 兼容层落到宿主的 `.aharou/plugins/sdk/`，返回它在容器里的路径。
     *
     * `.aharou` 在容器内被绑成 `/root/.aharou`，所以宿主写文件就等于写进容器，不必再走引擎。
     * 内容没变就不重写，避免每次起插件都碰一次磁盘。远程模式下容器在服务器上，本轮不处理。
     */
    private fun operitShimPath(): String? {
        if (executionModeHolder.currentMode() == ExecutionMode.REMOTE_SSH) return null
        return runCatching {
            val dir = File(installer.aharouDir, SHIM_DIR)
            if (!dir.isDirectory && !dir.mkdirs()) error("无法创建 ${dir.absolutePath}")
            SHIM_FILES.forEach { name ->
                val target = File(dir, name)
                val bytes = context.assets.open("plugin-ui/$name").use { it.readBytes() }
                if (!target.isFile || !target.readBytes().contentEquals(bytes)) {
                    target.writeBytes(bytes)
                }
            }
            "$CONTAINER_SHIM_DIR/${SHIM_FILES.first()}"
        }.onFailure {
            FileLogger.w(TAG, "Operit 兼容层落盘失败，插件里的 Tools.* 将不可用", it)
        }.getOrNull()
    }

    private companion object {
        const val TAG = "PluginRuntime"
        /** 兼容层文件：shim 本体与它 require 的 Compose DSL 运行时，必须同目录。 */
        val SHIM_FILES = listOf("operit-shim.js", "compose-dsl-runtime.js")
        const val SHIM_DIR = "plugins/sdk"
        const val CONTAINER_SHIM_DIR = "/root/.aharou/plugins/sdk"
        const val TOOL_TIMEOUT_MS = 120_000L
        const val IDLE_TIMEOUT_MS = 10 * 60_000L
        const val IDLE_CHECK_MS = 60_000L
        const val OVERLAY_MESSAGE_TIMEOUT_MS = 30_000L
        const val PROCESS_ORIGIN = "process"
        const val MAX_ERROR_CHARS = 300
        const val BACKEND_INVOKE_METHOD = "backend.invoke"
        const val IPC_DIR = "ipc"

        /** Unix socket 路径长度上限（sockaddr_un 为 108 字节，留余量）。 */
        const val MAX_UNIX_SOCKET_PATH_BYTES = 100
        const val IPC_TOKEN_BYTES = 16
        val ipcRandom = SecureRandom()

        /** 这些错误码表示进程没能起来或已经结束，下一次调用成功前不算「运行中」。 */
        val START_FAILURE_CODES = setOf("PLUGIN_START_FAILED", "PLUGIN_EXITED", "PLUGIN_CLOSED")
    }
}
