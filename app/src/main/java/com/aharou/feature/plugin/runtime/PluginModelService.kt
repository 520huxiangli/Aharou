package com.aharou.feature.plugin.runtime

import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIStreamChunk
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.ProviderInstanceFactory
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ToolRegistry
import com.aharou.feature.agent.domain.workflow.ContextTokenEstimator
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginHostPaths
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.settings.data.remote.ModelMetadataService
import com.aharou.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelContextPolicy
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import com.google.gson.Gson
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 插件模型句柄：把「供应商 + 模型 + 默认提示词/参数」封装成宿主托管的句柄，
 * 插件用它直接发起单次模型补全。不走聊天页 ViewModel，也不执行 Agent 工具循环。
 *
 * 请求可携带工具定义（宿主只透传给 provider、不执行）、assistant 工具调用与 tool 结果、
 * 各家的思考签名快照与图片；工具执行、跨轮上下文和 providerState 回传都由插件自己负责。
 *
 * 流式采用 start / read / cancel 的拉取式协议：请求体只经一次 JSON-RPC，
 * 事件在宿主缓冲后由插件按 cursor 批量读取，避免逐 token 跨进程调用。
 */
@Singleton
class PluginModelService internal constructor(
    private val pluginManager: PluginManager,
    private val providerRepository: AIProviderRepository,
    private val providerFactory: ProviderInstanceFactory,
    private val modelMetadataService: ModelMetadataService,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val toolRegistry: ToolRegistry,
    private val fileAccess: FileAccessProvider,
    private val homeResolver: PathHomeResolver,
    private val workspaceRepository: WorkspaceRepository,
    private val executionModeHolder: ExecutionModeHolder,
    private val scope: CoroutineScope
) {
    @Inject
    constructor(
        pluginManager: PluginManager,
        providerRepository: AIProviderRepository,
        providerFactory: ProviderInstanceFactory,
        modelMetadataService: ModelMetadataService,
        defaultModelSettingsRepository: DefaultModelSettingsRepository,
        toolRegistry: ToolRegistry,
        fileAccess: FileAccessProvider,
        homeResolver: PathHomeResolver,
        workspaceRepository: WorkspaceRepository,
        executionModeHolder: ExecutionModeHolder
    ) : this(
        pluginManager = pluginManager,
        providerRepository = providerRepository,
        providerFactory = providerFactory,
        modelMetadataService = modelMetadataService,
        defaultModelSettingsRepository = defaultModelSettingsRepository,
        toolRegistry = toolRegistry,
        fileAccess = fileAccess,
        homeResolver = homeResolver,
        workspaceRepository = workspaceRepository,
        executionModeHolder = executionModeHolder,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private data class InstallRevision(
        val version: String,
        val installRevision: String?,
        val installedAt: Long,
        val archiveSha256: String
    )

    private class Handle(
        val id: String,
        val pluginId: String,
        val pluginRevision: InstallRevision,
        val providerId: String,
        val model: String,
        val name: String?,
        val systemPrompt: String?,
        val params: PluginModelParams,
        val createdAt: Long
    )

    private data class BufferedEvent(val event: JsonObject, val chars: Int)

    private class Stream(
        val id: String,
        val pluginId: String,
        val handleId: String,
        val origin: String
    ) {
        val bufferLock = Any()
        val readLock = Mutex()
        val signal = kotlinx.coroutines.channels.Channel<Unit>(
            capacity = kotlinx.coroutines.channels.Channel.CONFLATED
        )
        val events = ArrayDeque<BufferedEvent>()
        var delivered = 0
        var bufferedChars = 0L
        @Volatile var done = false
        var status = "running"
        var final: JsonObject? = null
        var error: JsonObject? = null
        @Volatile var doneAt = 0L
        @Volatile var lastReadAt = System.currentTimeMillis()
        @Volatile var job: Job? = null
    }

    private val lifecycleLock = Any()
    private val pluginCloseRevisions = mutableMapOf<String, Long>()
    private val handles = ConcurrentHashMap<String, Handle>()
    private val streams = ConcurrentHashMap<String, Stream>()
    private val gson = Gson()

    init {
        scope.launch {
            while (isActive) {
                delay(CLEANUP_INTERVAL_MS)
                cleanupStale()
            }
        }
    }

    /** 已配置的供应商；不返回 Key、地址、自定义头或代理配置。 */
    suspend fun listProviders(pluginId: String): JsonElement {
        ensureAccess(pluginId)
        val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId()
        val providers = providerRepository.getAllProviders().first()
        return buildJsonObject {
            put("providers", JsonArray(providers.map { config ->
                buildJsonObject {
                    put("id", config.id)
                    put("name", config.name)
                    put("type", config.type.name.lowercase(Locale.ROOT))
                    put("enabled", config.isEnabled)
                    put("hasKey", config.hasUsableApiKey)
                    put("isPlugin", PluginProviderIds.isPluginId(config.id))
                    put("isDefault", config.id == defaultProviderId)
                    put("defaultModel", config.defaultModel)
                    put("selectedModel", config.selectedModel)
                    put("modelCount", config.models.size)
                }
            }))
        }
    }

    /** 供应商已添加的模型及元数据；默认不联网，不写回供应商配置。 */
    suspend fun listModels(pluginId: String, params: JsonObject): JsonElement {
        ensureAccess(pluginId)
        val providerId = PluginHostPaths.requireString(params, "providerId").trim()
        val config = requireProvider(providerId)
        val modelIds = configuredModels(config)
        val listed = modelIds.take(PluginModelJsonCodec.MAX_MODELS)
        val metadata = modelMetadataService.resolveAll(config.id, config.type, listed)
        return buildJsonObject {
            put("providerId", config.id)
            put("models", JsonArray(listed.map { id -> PluginModelJsonCodec.modelJson(metadata.getValue(id)) }))
            if (modelIds.size > listed.size) put("truncated", true)
        }
    }

    /** 创建句柄；provider/model 在每次请求时重新校验，用户改配置后下一次生效。 */
    suspend fun create(pluginId: String, params: JsonObject): JsonElement {
        val (plugin, closeRevision) = synchronized(lifecycleLock) {
            ensureAccess(pluginId) to (pluginCloseRevisions[pluginId] ?: 0L)
        }
        val providerId = PluginHostPaths.requireString(params, "providerId").trim()
        if (providerId.isEmpty()) throw PluginModelJsonCodec.paramInvalid("providerId is blank")
        if (PluginProviderIds.pluginIdOf(providerId) == pluginId) {
            throw PluginHostException(
                "SELF_PROVIDER_FORBIDDEN",
                "a plugin cannot create a model handle for its own provider"
            )
        }
        val config = requireProvider(providerId)
        ensureProviderUsable(config)
        val model = resolveModel(config, PluginModelJsonCodec.optionalString(params, "model"))
        val metadata = modelMetadataService.resolve(config.id, config.type, model)
        ensureChatModel(metadata)
        val systemPrompt = PluginModelJsonCodec.optionalString(params, "systemPrompt")?.also {
            if (it.length > PluginModelJsonCodec.MAX_SYSTEM_PROMPT_CHARS) {
                throw PluginModelJsonCodec.paramInvalid("systemPrompt too long")
            }
        }
        val modelParams = PluginModelJsonCodec.parseParams(params["params"])
        PluginModelJsonCodec.validateParams(modelParams, metadata)
        val name = PluginModelJsonCodec.optionalString(params, "name")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > PluginModelJsonCodec.MAX_HANDLE_NAME_CHARS) {
                    throw PluginModelJsonCodec.paramInvalid("name too long")
                }
            }
        val handle = Handle(
            id = UUID.randomUUID().toString(),
            pluginId = pluginId,
            pluginRevision = plugin.installRevision(),
            providerId = config.id,
            model = model,
            name = name,
            systemPrompt = systemPrompt,
            params = modelParams,
            createdAt = System.currentTimeMillis()
        )
        synchronized(lifecycleLock) {
            val currentPlugin = ensureAccess(pluginId)
            if (currentPlugin.installRevision() != handle.pluginRevision ||
                (pluginCloseRevisions[pluginId] ?: 0L) != closeRevision
            ) {
                throw PluginHostException("PLUGIN_INACTIVE", "plugin model access was closed or replaced")
            }
            enforceHandleLimit(pluginId)
            handles[handle.id] = handle
        }
        return buildJsonObject { put("handle", handleJson(handle)) }
    }

    fun close(pluginId: String, params: JsonObject): JsonElement {
        ensureAccess(pluginId)
        val handleId = PluginHostPaths.requireString(params, "handleId").trim()
        val handle = handles[handleId]?.takeIf { it.pluginId == pluginId }
            ?: throw PluginHostException("HANDLE_NOT_FOUND", "model handle not found: $handleId")
        closeHandle(handle)
        return buildJsonObject { put("ok", true) }
    }

    /** 发起一次流式补全；立即返回 streamId，事件由 [read] 拉取。 */
    suspend fun start(pluginId: String, params: JsonObject, origin: String): JsonElement {
        ensureAccess(pluginId)
        cleanupStale()
        if (params.toString().length > PluginModelJsonCodec.MAX_START_REQUEST_CHARS) {
            throw PluginHostException("REQUEST_TOO_LARGE", "start request is too large")
        }
        val handleId = PluginHostPaths.requireString(params, "handleId").trim()
        val handle = handles[handleId]?.takeIf { it.pluginId == pluginId }
            ?: throw PluginHostException("HANDLE_NOT_FOUND", "model handle not found: $handleId")
        val hostPaths = PluginHostPaths(
            fileAccess = fileAccess,
            homeResolver = homeResolver,
            workspaceRoot = ::workspaceRoot,
            pluginId = pluginId
        )
        val messages = PluginModelJsonCodec.parseMessages(params["messages"], hostPaths)
        if (messages.all { it.textContent().isBlank() && it.imagesOf().isEmpty() }) {
            throw PluginModelJsonCodec.paramInvalid("messages are empty")
        }
        val tools = PluginModelJsonCodec.parseTools(params["tools"], toolRegistry, gson)
        val systemPrompt = PluginModelJsonCodec.optionalString(params, "systemPrompt") ?: handle.systemPrompt
        if (systemPrompt != null && systemPrompt.length > PluginModelJsonCodec.MAX_SYSTEM_PROMPT_CHARS) {
            throw PluginModelJsonCodec.paramInvalid("systemPrompt too long")
        }
        val modelParams = PluginModelJsonCodec.mergeParams(
            handle.params,
            PluginModelJsonCodec.parseParams(params["params"])
        )
        val config = requireProvider(handle.providerId)
        ensureProviderUsable(config)
        val model = resolveModel(config, handle.model)
        val metadata = modelMetadataService.resolve(config.id, config.type, model)
        ensureChatModel(metadata)
        PluginModelJsonCodec.validateParams(modelParams, metadata)
        val estimated = ContextTokenEstimator.estimate(systemPrompt.orEmpty(), messages, tools)
        val budget = ModelContextPolicy.effectiveInputBudget(metadata)
        if (estimated >= budget) {
            throw PluginHostException(
                "CONTEXT_TOO_LARGE",
                "estimated input $estimated tokens exceeds budget $budget"
            )
        }
        val scopeId = "plugin-$pluginId-${handle.id}"
        val provider = try {
            providerFactory.create(config.copy(selectedModel = model), scopeId)
        } catch (e: IllegalStateException) {
            throw PluginHostException("PROVIDER_NO_KEY", e.message ?: "provider has no usable key")
        }
        modelParams.maxOutputTokens?.let { requested ->
            provider.maxOutputTokens = requested.coerceAtMost(
                metadata.outputTokens?.takeIf { it > 0 } ?: PluginModelJsonCodec.MAX_OUTPUT_TOKENS
            )
        }
        modelParams.temperature?.let { provider.temperature = it }
        val stream = Stream(
            id = UUID.randomUUID().toString(),
            pluginId = pluginId,
            origin = origin,
            handleId = handle.id
        )
        synchronized(lifecycleLock) {
            ensureAccess(pluginId)
            if (handles[handle.id] !== handle) {
                throw PluginHostException("HANDLE_NOT_FOUND", "model handle not found: $handleId")
            }
            enforceStreamLimit(pluginId)
            // 先绑定可取消的惰性任务再发布流，关闭操作不会漏掉尚未赋值的 job。
            val job = scope.launch(start = CoroutineStart.LAZY) {
                runStream(
                    stream = stream,
                    provider = provider,
                    systemPrompt = systemPrompt.orEmpty(),
                    messages = messages,
                    tools = tools,
                    params = modelParams,
                    secretValues = config.effectiveApiKeys.map { it.value }
                )
            }
            stream.job = job
            streams[stream.id] = stream
            job.start()
        }
        return buildJsonObject { put("streamId", stream.id) }
    }

    /**
     * 按 cursor 读取一批事件；[waitMs] 内没有新事件时返回空批次。
     * done=true 时带 status 与 final/error。
     */
    suspend fun read(pluginId: String, params: JsonObject): JsonElement {
        ensureAccess(pluginId)
        cleanupStale()
        val streamId = PluginHostPaths.requireString(params, "streamId").trim()
        val stream = streams[streamId]?.takeIf { it.pluginId == pluginId }
            ?: throw PluginHostException("STREAM_NOT_FOUND", "model stream not found: $streamId")
        val cursor = PluginModelJsonCodec.optionalInt(params, "cursor") ?: 0
        if (cursor < 0) throw PluginModelJsonCodec.paramInvalid("cursor must be >= 0")
        val maxEvents = (PluginModelJsonCodec.optionalInt(params, "maxEvents") ?: DEFAULT_READ_EVENTS)
            .coerceIn(1, MAX_READ_EVENTS)
        val waitMs = (PluginModelJsonCodec.optionalLong(params, "waitMs") ?: DEFAULT_READ_WAIT_MS)
            .coerceIn(MIN_READ_WAIT_MS, MAX_READ_WAIT_MS)
        return stream.readLock.withLock {
            val deadline = System.currentTimeMillis() + waitMs
            var result: JsonObject? = null
            while (result == null) {
                result = takeReadResult(stream, cursor, maxEvents)
                if (result == null) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) {
                        result = emptyReadResult(stream)
                    } else {
                        withTimeoutOrNull(remaining) { stream.signal.receive() }
                    }
                }
            }
            stream.lastReadAt = System.currentTimeMillis()
            result ?: emptyReadResult(stream)
        }
    }

    fun cancel(pluginId: String, params: JsonObject): JsonElement {
        ensureAccess(pluginId)
        val streamId = PluginHostPaths.requireString(params, "streamId").trim()
        val stream = streams[streamId]?.takeIf { it.pluginId == pluginId }
            ?: throw PluginHostException("STREAM_NOT_FOUND", "model stream not found: $streamId")
        cancelStream(stream)
        return buildJsonObject { put("ok", true) }
    }

    /** 页面关闭时取消该页面发起的流，不影响同插件的 runtime 请求。 */
    fun closeOrigin(origin: String) {
        streams.values.filter { it.origin == origin }.forEach { cancelStream(it) }
    }

    /** 插件停用、卸载或版本替换时调用：关闭全部句柄并取消在途流。 */
    fun closePlugin(pluginId: String) {
        val closing = synchronized(lifecycleLock) {
            pluginCloseRevisions[pluginId] = (pluginCloseRevisions[pluginId] ?: 0L) + 1L
            handles.values.filter { it.pluginId == pluginId }
                .forEach { handles.remove(it.id, it) }
            streams.values.filter { it.pluginId == pluginId }
        }
        closing.forEach(::cancelStream)
    }

    private suspend fun runStream(
        stream: Stream,
        provider: AIProvider,
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        params: PluginModelParams,
        secretValues: List<String>
    ) {
        val startedAt = System.currentTimeMillis()
        val accumulated = StringBuilder()
        val deltaLock = Any()
        val pending = StringBuilder()
        var pendingType: String? = null

        fun flushDeltaLocked() {
            if (pending.isEmpty()) return
            val type = pendingType ?: "text"
            val text = pending.toString()
            pending.setLength(0)
            pendingType = null
            var offset = 0
            while (offset < text.length) {
                val end = minOf(offset + MAX_TEXT_EVENT_CHARS, text.length)
                emit(stream, PluginModelJsonCodec.textEvent(type, text.substring(offset, end)))
                offset = end
            }
        }

        fun flushDelta() {
            synchronized(deltaLock) { flushDeltaLocked() }
        }

        fun appendDelta(type: String, text: String) {
            if (text.isEmpty()) return
            synchronized(deltaLock) {
                if (pendingType != null && pendingType != type) flushDeltaLocked()
                pendingType = type
                pending.append(text)
                if (pending.length >= MAX_TEXT_EVENT_CHARS) flushDeltaLocked()
            }
        }

        var finalResponse: AIResponse? = null
        try {
            coroutineScope {
                val ticker = launch {
                    while (isActive && !stream.done) {
                        delay(DELTA_FLUSH_INTERVAL_MS)
                        flushDelta()
                    }
                }
                try {
                    provider.completeStream(systemPrompt, messages, tools, params.reasoningEffort)
                        .collect { chunk ->
                            if (stream.done) return@collect
                            when (chunk) {
                                is AIStreamChunk.TextDelta -> {
                                    accumulated.append(chunk.text)
                                    appendDelta("text", chunk.text)
                                }
                                is AIStreamChunk.ReasoningDelta -> appendDelta("reasoning", chunk.text)
                                is AIStreamChunk.ToolCallDeclared -> {
                                    flushDelta()
                                    emit(stream, buildJsonObject {
                                        put("type", "toolCall")
                                        put("name", chunk.name)
                                    })
                                }
                                is AIStreamChunk.Retrying -> {
                                    flushDelta()
                                    emit(stream, PluginModelJsonCodec.retryEvent(chunk))
                                }
                                is AIStreamChunk.KeySwitched -> {
                                    flushDelta()
                                    emit(stream, buildJsonObject {
                                        put("type", "keySwitch")
                                        put("index", chunk.newIndex)
                                        put("total", chunk.total)
                                    })
                                }
                                is AIStreamChunk.Final -> { flushDelta(); finalResponse = chunk.response }
                                else -> Unit
                            }
                        }
                    flushDelta()
                    val response = finalResponse
                        ?: AIResponse(content = accumulated.toString())
                    finishSuccess(stream, response, System.currentTimeMillis() - startedAt)
                } finally {
                    ticker.cancel()
                }
            }
        } catch (e: CancellationException) {
            flushDelta()
            finishCancelled(stream)
            throw e
        } catch (e: Exception) {
            flushDelta()
            finishError(stream, e, accumulated.toString(), secretValues)
        }
    }

    private fun emit(stream: Stream, event: JsonObject) {
        val chars = event.toString().length
        synchronized(stream.bufferLock) {
            if (stream.done) return
            if (stream.events.size >= MAX_BUFFERED_EVENTS || stream.bufferedChars + chars > MAX_BUFFERED_CHARS) {
                stream.done = true
                stream.status = "error"
                stream.doneAt = System.currentTimeMillis()
                stream.error = PluginModelJsonCodec.errorJson(
                    "STREAM_BUFFER_OVERFLOW",
                    "stream buffer overflow; read the stream more frequently"
                )
            } else {
                stream.events.addLast(BufferedEvent(event, chars))
                stream.bufferedChars += chars
            }
        }
        stream.signal.trySend(Unit)
        if (stream.done) stream.job?.cancel()
    }

    private fun takeReadResult(stream: Stream, cursor: Int, maxEvents: Int): JsonObject? {
        synchronized(stream.bufferLock) {
            if (cursor < stream.delivered || cursor > stream.delivered + stream.events.size) {
                throw PluginHostException("CURSOR_INVALID", "cursor is out of range")
            }
            if (stream.events.isEmpty() && !stream.done) return null
            val result = mutableListOf<JsonObject>()
            var chars = 0
            while (result.size < maxEvents && stream.events.isNotEmpty()) {
                val next = stream.events.first()
                if (result.isNotEmpty() && chars + next.chars > MAX_READ_CHARS) break
                stream.events.removeFirst()
                stream.bufferedChars -= next.chars
                stream.delivered += 1
                chars += next.chars
                result += next.event
            }
            return readResultJson(stream, result)
        }
    }

    private fun emptyReadResult(stream: Stream): JsonObject =
        synchronized(stream.bufferLock) { readResultJson(stream, emptyList()) }

    private fun readResultJson(stream: Stream, events: List<JsonObject>): JsonObject = buildJsonObject {
        val drained = stream.done && stream.events.isEmpty()
        put("streamId", stream.id)
        put("events", JsonArray(events))
        put("cursor", stream.delivered)
        put("done", drained)
        if (drained) {
            put("status", stream.status)
            stream.final?.let { put("final", it) }
            stream.error?.let { put("error", it) }
        }
    }

    private fun finishSuccess(stream: Stream, response: AIResponse, durationMs: Long) {
        val final = PluginModelJsonCodec.responseJson(response, durationMs)
        synchronized(stream.bufferLock) {
            if (stream.done) return
            stream.done = true
            stream.status = "success"
            stream.final = final
            stream.doneAt = System.currentTimeMillis()
        }
        stream.signal.trySend(Unit)
    }

    private fun finishCancelled(stream: Stream) {
        synchronized(stream.bufferLock) {
            if (stream.done) return
            stream.done = true
            stream.status = "cancelled"
            stream.doneAt = System.currentTimeMillis()
        }
        stream.signal.trySend(Unit)
    }

    private fun finishError(
        stream: Stream,
        error: Throwable,
        partial: String,
        secretValues: List<String>
    ) {
        val (code, message) = PluginModelJsonCodec.mapError(error)
        val payload = buildJsonObject {
            put("code", code)
            put("message", PluginModelJsonCodec.sanitizeMessage(message, secretValues))
            if (partial.isNotBlank()) {
                put("partialContent", partial.take(PluginModelJsonCodec.MAX_ERROR_PARTIAL_CHARS))
                if (partial.length > PluginModelJsonCodec.MAX_ERROR_PARTIAL_CHARS) {
                    put("partialContentTruncated", true)
                }
            }
        }
        synchronized(stream.bufferLock) {
            if (stream.done) return
            stream.done = true
            stream.status = "error"
            stream.error = payload
            stream.doneAt = System.currentTimeMillis()
        }
        stream.signal.trySend(Unit)
    }

    private fun cancelStream(stream: Stream) {
        synchronized(stream.bufferLock) {
            if (!stream.done) {
                stream.done = true
                stream.status = "cancelled"
                stream.doneAt = System.currentTimeMillis()
            }
        }
        stream.signal.trySend(Unit)
        stream.job?.cancel()
    }

    private fun closeHandle(handle: Handle) {
        val closing = synchronized(lifecycleLock) {
            handles.remove(handle.id, handle)
            streams.values.filter { it.handleId == handle.id }
        }
        closing.forEach(::cancelStream)
    }

    private fun cleanupStale() {
        val now = System.currentTimeMillis()
        streams.values.filter { it.done && now - it.doneAt > DONE_TTL_MS }
            .forEach { streams.remove(it.id, it) }
        streams.values.filter { !it.done && now - it.lastReadAt > STREAM_IDLE_MS }
            .forEach { cancelStream(it) }
    }

    private fun ensureAccess(pluginId: String): InstalledPlugin {
        pluginManager.ensureLoaded()
        val plugin = pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
        if (plugin.content.modelAccess == null) {
            throw PluginHostException(
                "MODEL_ACCESS_NOT_DECLARED",
                "plugin did not declare contributes.modelAccess"
            )
        }
        val revision = plugin.installRevision()
        handles.values
            .filter { it.pluginId == pluginId && it.pluginRevision != revision }
            .forEach(::closeHandle)
        return plugin
    }

    private fun InstalledPlugin.installRevision(): InstallRevision = InstallRevision(
        version = record.version,
        installRevision = record.installRevision,
        installedAt = record.installedAt,
        archiveSha256 = record.archiveSha256
    )

    private suspend fun requireProvider(providerId: String): AIProviderConfig =
        providerRepository.getProviderById(providerId)
            ?: throw PluginHostException("PROVIDER_NOT_FOUND", "provider not found: $providerId")

    private fun ensureProviderUsable(config: AIProviderConfig) {
        if (!config.isEnabled) {
            throw PluginHostException("PROVIDER_DISABLED", "provider is disabled: ${config.id}")
        }
        if (!config.hasUsableApiKey) {
            throw PluginHostException("PROVIDER_NO_KEY", "provider has no usable key: ${config.id}")
        }
    }

    private fun resolveModel(config: AIProviderConfig, requested: String?): String {
        val model = requested?.trim()?.takeIf { it.isNotEmpty() } ?: config.effectiveModel
        if (model.isBlank()) {
            throw PluginHostException("MODEL_NOT_AVAILABLE", "provider has no model: ${config.id}")
        }
        val available = configuredModels(config)
        if (model !in available) {
            throw PluginHostException(
                "MODEL_NOT_AVAILABLE",
                "model $model is not in provider ${config.id}"
            )
        }
        return model
    }

    private fun configuredModels(config: AIProviderConfig): List<String> =
        (config.models + listOf(config.defaultModel, config.selectedModel))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun ensureChatModel(metadata: ModelMetadata) {
        if (metadata.modelType != ModelMetadata.ModelType.CHAT) {
            throw PluginHostException("MODEL_UNSUPPORTED", "model is not a chat model: ${metadata.id}")
        }
    }

    private fun enforceHandleLimit(pluginId: String) {
        cleanupStale()
        if (handles.values.count { it.pluginId == pluginId } >= MAX_HANDLES_PER_PLUGIN) {
            throw PluginHostException("HANDLE_LIMIT", "too many model handles for this plugin")
        }
        if (handles.size >= MAX_HANDLES_TOTAL) {
            throw PluginHostException("HANDLE_LIMIT", "too many model handles")
        }
    }

    private fun enforceStreamLimit(pluginId: String) {
        val active = streams.values.count { !it.done }
        if (streams.values.count { !it.done && it.pluginId == pluginId } >= MAX_STREAMS_PER_PLUGIN) {
            throw PluginHostException("STREAM_LIMIT", "too many active model streams for this plugin")
        }
        if (active >= MAX_STREAMS_TOTAL) {
            throw PluginHostException("STREAM_LIMIT", "too many active model streams")
        }
    }

    private fun AgentMessage.textContent(): String = when (this) {
        is AgentMessage.UserMessage -> content
        is AgentMessage.AssistantMessage -> content
        is AgentMessage.ToolResultMessage -> result
    }

    private fun AgentMessage.imagesOf(): List<AgentImage> = when (this) {
        is AgentMessage.UserMessage -> images
        is AgentMessage.AssistantMessage -> images
        is AgentMessage.ToolResultMessage -> images
    }

    /** 当前工作区在插件可见路径空间里的根：远程用远端绝对路径，本地用容器内 `$HOME/workspace`。 */
    private fun workspaceRoot(): String =
        if (executionModeHolder.currentMode() == ExecutionMode.REMOTE_SSH) {
            workspaceRepository.currentPath()
        } else {
            homeResolver.home().trimEnd('/') + "/workspace"
        }

    private fun handleJson(handle: Handle): JsonObject = buildJsonObject {
        put("id", handle.id)
        put("providerId", handle.providerId)
        put("model", handle.model)
        handle.name?.let { put("name", it) }
        put("params", PluginModelJsonCodec.paramsJson(handle.params))
        put("createdAt", handle.createdAt)
    }

    private companion object {
        const val MAX_HANDLES_PER_PLUGIN = 16
        const val MAX_HANDLES_TOTAL = 128
        const val MAX_STREAMS_PER_PLUGIN = 8
        const val MAX_STREAMS_TOTAL = 32

        const val DEFAULT_READ_EVENTS = 100
        const val MAX_READ_EVENTS = 500
        const val MIN_READ_WAIT_MS = 0L
        const val DEFAULT_READ_WAIT_MS = 10_000L
        const val MAX_READ_WAIT_MS = 20_000L
        const val MAX_READ_CHARS = 256 * 1024

        const val MAX_TEXT_EVENT_CHARS = 16 * 1024
        const val DELTA_FLUSH_INTERVAL_MS = 50L
        const val MAX_BUFFERED_EVENTS = 1_024
        const val MAX_BUFFERED_CHARS = 2L * 1024 * 1024

        const val STREAM_IDLE_MS = 5 * 60_000L
        const val DONE_TTL_MS = 5 * 60_000L
        const val CLEANUP_INTERVAL_MS = 60_000L
    }
}
