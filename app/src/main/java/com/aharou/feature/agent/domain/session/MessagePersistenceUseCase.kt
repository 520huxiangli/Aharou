package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSearchMatch
import com.aharou.feature.agent.data.local.dao.ChatVariantVersion
import com.aharou.feature.agent.data.local.dao.toEntity
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aharou.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.domain.tool.boundedJsonForParse
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.DIRECTORY_MIME_TYPE
import com.aharou.feature.agent.presentation.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.LinkedHashMap
import java.util.PriorityQueue
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal data class ChatCursor(val timestamp: Long, val id: String)

@Singleton
class MessagePersistenceUseCase @Inject constructor(
    private val agentMessageDao: AgentMessageDao,
    private val agentDatabase: AgentDatabase,
    private val messageArchiveStore: MessageArchiveStore
) {
    @Inject lateinit var careInterests: com.aharou.feature.agent.domain.suggestion.CareInterests
    private val json = Json { ignoreUnknownKeys = true }

    /** agent_messages 表变更版本号：任何写路径（含 rewind 删除、压缩标记、冷启动清理）触发递增，
     *  作为 [buildHistory] 缓存的失效信号。InvalidationTracker 监听表级变更，覆盖所有 DAO 写入。 */
    private val dbVersion = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * 历史消息缓存：只留最近访问的若干会话。
     *
     * 以前是无限增长的 HashMap——用户切过的历史会话，整份消息列表会一直留在内存里直到进程结束
     * （一个会话几千条消息很常见）。用 access-order 的 LinkedHashMap 做 LRU，超上限自动淘汰最旧的。
     */
    private val historyCache = object : LinkedHashMap<String, HistoryEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoryEntry>?): Boolean =
            size > MAX_CACHED_HISTORY_SESSIONS
    }

    private class HistoryEntry(
        val version: Long,
        val pendingToolMarker: String,
        val messages: List<AgentMessage>
    )

    init {
        agentDatabase.invalidationTracker.addObserver(
            object : androidx.room.InvalidationTracker.Observer(arrayOf("agent_messages")) {
                override fun onInvalidated(tables: Set<String>) {
                    dbVersion.incrementAndGet()
                }
            }
        )
    }

    /** 内嵌图片 base64 的 LRU 缓存：key = path:size:lastModified，避免工具循环中
     *  每轮 LLM 调用都重读文件 + 编码。带条目与总字节双重上限。 */
    private val imageBase64Cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_IMAGE_CACHE_ENTRIES
    }
    private var imageCacheBytes = 0L

    private fun cachedImageBase64(key: String): String? = synchronized(imageBase64Cache) { imageBase64Cache[key] }

    private fun cacheImageBase64(key: String, value: String) {
        synchronized(imageBase64Cache) {
            val old = imageBase64Cache.put(key, value)
            imageCacheBytes += value.length - (old?.length ?: 0)
            while (imageCacheBytes > MAX_IMAGE_CACHE_BYTES && imageBase64Cache.isNotEmpty()) {
                val it = imageBase64Cache.entries.iterator()
                val eldest = it.next()
                it.remove()
                imageCacheBytes -= eldest.value.length
            }
        }
    }

    // 单调递增时间戳：保证同毫秒内多次落库的顺序稳定（assistant 永远在其 tool 结果之前）。
    @Volatile
    private var lastTimestamp = 0L

    @Synchronized
    fun nextTimestamp(): Long {
        val now = System.currentTimeMillis()
        val ts = if (now > lastTimestamp) now else lastTimestamp + 1
        lastTimestamp = ts
        return ts
    }

    suspend fun persist(
        sessionId: String,
        role: MessageRole,
        content: String,
        id: String = UUID.randomUUID().toString(),
        toolCalls: List<ToolCall> = emptyList(),
        toolCallId: String? = null,
        toolName: String? = null,
        toolArgs: String? = null,
        isError: Boolean = false,
        reasoning: String? = null,
        signature: String? = null,
        thinkingBlocksJson: String? = null,
        attachments: List<AgentAttachment> = emptyList(),
        inputTokens: Int = 0,
        outputTokens: Int = 0,
        cachedInputTokens: Int = 0,
        isCompacted: Boolean = false,
        isContextExcluded: Boolean = false,
        toolImages: List<com.aharou.feature.agent.domain.model.AgentImage> = emptyList()
    ) {
        val entity = AgentMessageEntity(
            id = id,
            sessionId = sessionId,
            role = role.name,
            content = content,
            timestamp = nextTimestamp(),
            toolCallsJson = if (toolCalls.isNotEmpty()) json.encodeToString(toolCalls) else null,
            toolCallId = toolCallId,
            toolName = toolName,
            toolArgs = toolArgs,
            isError = isError,
            reasoning = reasoning,
            signature = signature,
            thinkingBlocksJson = thinkingBlocksJson,
            attachmentsJson = if (attachments.isNotEmpty()) json.encodeToString(attachments) else null,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens,
            isCompacted = isCompacted,
            isContextExcluded = isContextExcluded
        )
        agentMessageDao.insert(prepareForStorage(entity))
        if (role == MessageRole.USER && !isCompacted && !isContextExcluded && ::careInterests.isInitialized) {
            careInterests.afterUser(sessionId, id, content)
        }
        if (role == MessageRole.TOOL && toolImages.isNotEmpty() && attachments.none { it.isImage }) {
            messageArchiveStore.cacheToolImages(entity, toolImages)
        }
        invalidateHistory(sessionId)
    }

    internal fun chatChanges() = agentDatabase.invalidationTracker.createFlow("agent_messages")

    internal suspend fun chatRows(
        sessionId: String, cursor: ChatCursor?, newer: Boolean, inclusive: Boolean, limit: Int,
    ): List<AgentMessageEntity> {
        val rows = when {
            cursor == null -> agentMessageDao.chatTail(sessionId, limit)
            newer -> agentMessageDao.chatAfter(sessionId, cursor.timestamp, cursor.id, inclusive, limit)
            else -> agentMessageDao.chatBefore(sessionId, cursor.timestamp, cursor.id, limit)
        }
        return rows.map { it.forDisplay() }
    }

    internal suspend fun chatVersions(sessionId: String, groups: List<String>): Map<String, List<ChatVariantVersion>> =
        agentMessageDao.chatVariantVersions(sessionId, groups).groupBy { it.variantGroupId }

    /** 一次性读取会话的全部消息，供子代理结果检查等「一次读全量」场景。 */
    suspend fun getMessagesOnce(sessionId: String): List<AgentMessageEntity> =
        agentMessageDao.getMessagesBySessionOnce(sessionId)

    suspend fun prepareForStorage(entity: AgentMessageEntity): AgentMessageEntity =
        messageArchiveStore.prepareForStorage(entity)

    suspend fun restore(entity: AgentMessageEntity): AgentMessageEntity = messageArchiveStore.restore(entity)

    suspend fun restoreAll(entities: List<AgentMessageEntity>): List<AgentMessageEntity> =
        messageArchiveStore.restoreAll(entities)

    suspend fun searchInWorkspace(workspacePath: String, keyword: String, limit: Int): List<ChatSearchMatch> {
        if (keyword.isBlank() || limit <= 0) return emptyList()
        val newestFirst = compareByDescending<ChatSearchMatch> { it.timestamp }.thenByDescending { it.messageId }
        // 最小堆维护最新的前 limit 条命中：最旧的在堆顶，避免每次命中对整表重新排序。
        val topHits = PriorityQueue<ChatSearchMatch>(limit.coerceAtMost(64) + 1, newestFirst.reversed())
        for (session in agentDatabase.chatSessionDao().getAllSessionsByWorkspaceOnce(workspacePath)) {
            var timestamp = Long.MIN_VALUE
            var id = ""
            while (true) {
                currentCoroutineContext().ensureActive()
                val page = agentMessageDao.getPageBySessionAfter(session.id, timestamp, id, 16)
                if (page.isEmpty()) break
                for (message in page) {
                    currentCoroutineContext().ensureActive()
                    if (message.isCompacted || message.isContextSummary || message.isCompactionMarker ||
                        (message.role != MessageRole.USER.name && message.role != MessageRole.ASSISTANT.name)) continue
                    // 堆已满且当前消息比堆顶最旧命中还要老时，无需再做外部归档磁盘读取或字符串匹配。
                    if (topHits.size >= limit) {
                        val oldestKept = topHits.peek()
                        if (oldestKept != null && (message.timestamp < oldestKept.timestamp ||
                                (message.timestamp == oldestKept.timestamp && message.id <= oldestKept.messageId))) {
                            continue
                        }
                    }
                    val content = messageArchiveStore.restoreContentForSearch(message)
                    val index = content.indexOf(keyword, ignoreCase = true)
                    if (index < 0) continue
                    val start = (index - 40).coerceAtLeast(0)
                    val end = (index + keyword.length + 40).coerceAtMost(content.length)
                    val snippet = buildString {
                        if (start > 0) append('\u2026')
                        append(content, start, end)
                        if (end < content.length) append('\u2026')
                    }
                    val candidate = ChatSearchMatch(message.id, session.id, session.title, message.role, snippet, message.timestamp)
                    if (topHits.size < limit) {
                        topHits.offer(candidate)
                    } else {
                        val oldest = topHits.peek()
                        if (oldest != null && newestFirst.compare(candidate, oldest) < 0) {
                            topHits.poll()
                            topHits.offer(candidate)
                        }
                    }
                }
                timestamp = page.last().timestamp
                id = page.last().id
            }
        }
        currentCoroutineContext().ensureActive()
        return topHits.sortedWith(newestFirst)
    }

    fun invalidateHistory(sessionId: String) {
        dbVersion.incrementAndGet()
        synchronized(historyCache) {
            historyCache.remove(sessionId)
        }
    }

    /**
     * thinking 签名失效（400）时清掉该会话历史里的签名快照，返回受影响行数。
     * 不清 `reasoning`：思考文本仍要在界面上看得见，只是不能再回传给模型。
     */
    suspend fun clearThinkingSignatures(sessionId: String): Int {
        val cleared = agentMessageDao.clearThinkingSignatures(sessionId)
        if (cleared > 0) invalidateHistory(sessionId)
        return cleared
    }

    suspend fun rewindConversation(sessionId: String, cutoff: Long) {
        val removed = agentMessageDao.getMessagesBySessionOnce(sessionId).filter {
            it.timestamp >= cutoff || it.isContextSummary || it.isCompactionMarker
        }
        agentMessageDao.rewindConversation(sessionId, cutoff)
        invalidateHistory(sessionId)
        removed.forEach { messageArchiveStore.deleteMessage(it.sessionId, it.id) }
    }

    suspend fun deleteMessagesFromTimestamp(sessionId: String, timestamp: Long) {
        val removed = agentMessageDao.getMessagesBySessionOnce(sessionId).filter { it.timestamp >= timestamp }
        agentMessageDao.deleteMessagesFromTimestamp(sessionId, timestamp)
        invalidateHistory(sessionId)
        removed.forEach { messageArchiveStore.deleteMessage(it.sessionId, it.id) }
    }

    suspend fun deleteMessage(messageId: String) {
        val message = agentMessageDao.getMessageById(messageId) ?: return
        val removed = if (message.role == MessageRole.USER.name) {
            agentMessageDao.getMessagesBySessionOnce(message.sessionId).filter { it.timestamp > message.timestamp }
        } else emptyList()
        if (message.role == MessageRole.USER.name) {
            agentMessageDao.deleteMessagesAfterTimestamp(message.sessionId, message.timestamp)
        }
        agentMessageDao.deleteMessageById(messageId)
        invalidateHistory(message.sessionId)
        (removed + message).forEach { messageArchiveStore.deleteMessage(it.sessionId, it.id) }
    }

    suspend fun updateContent(messageId: String, newContent: String) {
        val entity = agentMessageDao.getMessageById(messageId) ?: return
        val stored = prepareForStorage(entity.copy(
            content = newContent,
            reasoning = null,
            toolCallsJson = null,
            toolArgs = null,
            signature = null,
            thinkingBlocksJson = null,
            attachmentsJson = null
        ))
        agentMessageDao.updateMessageContent(messageId, stored.content)
        invalidateHistory(entity.sessionId)
    }

    companion object {
        /**
         * 单条消息各文本字段的持久化上限（UTF-8 字节数）。远小于 SQLite CursorWindow 单窗口约 2MB
         * 的硬限制，防止超大内容撑爆数据行导致读取消息时崩溃。
         *
         * 按字节而非字符设限：中文等文本单字符最多占 3 字节，字符数上限约束不住真实占用。
         * 也不能只限制单个字段——同一条消息可同时带正文、思考、工具入参等多份大快照，
         * 各字段上限之和（约 720KB）必须整体留在窗口大小之下，否则该行可能因窗口预填充
         * 而无处安放，读取时抛 IllegalStateException「Couldn't read row N, col 0 from CursorWindow」。
         */
        const val MAX_CONTENT_BYTES = 150_000
        const val MAX_SNAPSHOT_BYTES = 100_000
        const val MAX_ATTACHMENTS_BYTES = 20_000
        /** 工具入参上限：与正文同量级，长参数（如大段文件内容）能完整落库、由 UI 限高滚动查看。 */
        const val MAX_TOOL_ARGS_BYTES = 150_000

        /**
         * 回放时单个归档字段最多读回的字节数。
         *
         * 上面几个落库上限只约束数据库行；超限的部分归档到磁盘，回放时读回的是**原长整串**。
         * 回放只要「能解析、能拼进上下文」的量，整份读回等于把长会话所有大字段同时物化到堆上。
         * 50 万字节比落库上限留了三倍余量，正常消息一条都不会被截。
         */
        const val MAX_HISTORY_FIELD_BYTES = 500_000
        const val IMAGE_OMITTED_MARKER = "[图片已省略：内嵌图片数据过大]"
        const val CONTENT_TRUNCATED_MARKER = "…[内容过长，已截断]"
        /** 图片 base64 缓存条目上限。 */
        private const val MAX_IMAGE_CACHE_ENTRIES = 12

        /** 历史消息缓存保留的会话数：按最近访问淘汰，不设上限时内存只增不减。 */
        private const val MAX_CACHED_HISTORY_SESSIONS = 8
        /** 图片 base64 缓存总字节上限（base64 为原始大小的 ~4/3，48MB 约可存 36MB 原始图片）。 */
        private const val MAX_IMAGE_CACHE_BYTES = 48L * 1024 * 1024

        /** 内嵌 base64 图片 data URL（`data:image/...;base64,...`）。 */
        private val INLINE_BASE64_IMAGE = Regex("""data:image/[a-zA-Z0-9.+-]+;base64,[A-Za-z0-9+/=\r\n]+""")

        /** UTF-8 单字符最多占 3 字节，故 [String.length] 的三倍不超上限时无需实际编码即可放行。 */
        private fun definitelyFits(raw: String, maxBytes: Int): Boolean =
            raw.length.toLong() * 3 <= maxBytes

        /**
         * 落库前的内容净化，为所有 provider/模型提供统一兜底防线：
         * 1. 剥离内嵌的 base64 图片 data URL（替换为占位说明），此类内容本不该进数据库文本；
         * 2. 剥离后仍超长的内容按 UTF-8 字节截断到 [MAX_CONTENT_BYTES]，避免任何超大行触发 CursorWindow 崩溃。
         */
        internal fun sanitizeContent(raw: String): String {
            if (definitelyFits(raw, MAX_CONTENT_BYTES) && !raw.contains("data:image/", ignoreCase = true)) {
                return raw
            }
            val stripped = INLINE_BASE64_IMAGE.replace(raw, IMAGE_OMITTED_MARKER)
            val capped = capBytes(stripped, MAX_CONTENT_BYTES)
            return if (capped.length < stripped.length) capped + CONTENT_TRUNCATED_MARKER else capped
        }

        /**
         * 构建有界数据库投影时按 UTF-8 码点边界限长，不切出半个代理对。
         * 完整字段由 MessageArchiveStore 先存档，JSON 与签名仅在数据库中保留短引用。
         */
        internal fun capBytes(raw: String, maxBytes: Int): String {
            if (definitelyFits(raw, maxBytes)) return raw
            var used = 0
            var i = 0
            while (i < raw.length) {
                val c = raw[i]
                val isPair = c.isHighSurrogate() && i + 1 < raw.length && raw[i + 1].isLowSurrogate()
                val charBytes = when {
                    isPair -> 4
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    else -> 3
                }
                if (used + charBytes > maxBytes) break
                used += charBytes
                i += if (isPair) 2 else 1
            }
            return if (i >= raw.length) raw else raw.substring(0, i)
        }
    }

    /**
     * 从持久化的消息重建合法的上下文历史。
     * 关键：只保留「assistant 的 tool_call」与「tool 结果」能配对成功的部分，
     * 丢弃任何一方缺失的悬挂项，避免回放出现孤儿 tool_use / tool_result 违反 API 约束。
     * 已被上下文压缩标记的消息（isCompacted=true）不参与回放。
     */
    suspend fun buildHistory(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        // 版本化缓存：agent_messages 表无变更且 marker 相同时直接复用上次重建结果，
        // 避免工具循环中每轮 LLM 调用都全量读库 + 多次遍历 + JSON 解码。
        // InvalidationTracker 覆盖所有写路径（含 rewind 删除、压缩标记、冷启动清理），不会漏失效。
        val version = dbVersion.get()
        synchronized(historyCache) {
            historyCache[sessionId]?.let { cached ->
                if (cached.version == version && cached.pendingToolMarker == pendingToolMarker) {
                    return cached.messages
                }
            }
        }
        val messages = withContext(Dispatchers.IO) {
            buildHistoryUncached(sessionId, pendingToolMarker)
        }
        synchronized(historyCache) {
            historyCache[sessionId] = HistoryEntry(version, pendingToolMarker, messages)
        }
        return messages
    }

    private suspend fun buildHistoryUncached(sessionId: String, pendingToolMarker: String): List<AgentMessage> {
        val stored = agentMessageDao.getHistoryRowsBySessionOnce(sessionId)
            .map { it.toEntity() }
            .filter { !it.isCompacted && !it.isContextExcluded }
        // 回放只要「解析得动、拼得进上下文」的量：超长字段有界读回（带截断标记），
        // 否则几千条消息的会话会在每轮 LLM 调用前把档案里所有大字段同时拉上堆。
        val entities = stored.map { messageArchiveStore.restoreBounded(it, MAX_HISTORY_FIELD_BYTES) }

        // 第一遍：求 assistant 声明的 toolCallId 与 tool 结果 toolCallId 的交集。
        val declaredIds = mutableSetOf<String>()
        val resultIds = mutableSetOf<String>()
        for (e in entities) {
            when (MessageRole.valueOf(e.role)) {
                MessageRole.ASSISTANT -> e.toolCallsJson?.let {
                    runCatching { json.decodeFromString<List<ToolCall>>(boundedJsonForParse(it)) }
                        .getOrNull()?.forEach { tc -> declaredIds.add(tc.id) }
                }
                MessageRole.TOOL -> {
                    // 只有真正完成的结果才计入配对；执行中占位行（完成事件未回来的孤儿）不算。
                    if (!e.content.startsWith(pendingToolMarker) &&
                        !e.content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
                    ) {
                        e.toolCallId?.let { resultIds.add(it) }
                    }
                }
                else -> {}
            }
        }
        val validIds = declaredIds intersect resultIds

        // 第二遍：构建消息，过滤掉无法配对的工具调用 / 工具结果。
        val result = mutableListOf<AgentMessage>()
        for (e in entities) {
            when (MessageRole.valueOf(e.role)) {
                MessageRole.USER -> {
                    val rawContent = if (e.isCompactionMarker) CONTEXT_COMPACTION_MARKER else e.content
                    val attachments = if (!e.isCompactionMarker) {
                        e.attachmentsJson?.let {
                            runCatching { json.decodeFromString<List<AgentAttachment>>(boundedJsonForParse(it)) }.getOrNull()
                        } ?: emptyList()
                    } else emptyList()

                    val finalContent = if (attachments.isNotEmpty()) {
                        val attachmentText = buildString {
                            append("附件：")
                            attachments.forEach { att ->
                                append('\n')
                                append("- ")
                                append(att.fileName)
                                if (att.mimeType == DIRECTORY_MIME_TYPE) append("（目录）")
                                append("：")
                                append(att.containerPath)
                            }
                            // 与 ChatAttachmentUtils 的实时拼装保持一致：目录只给路径，提示模型自行遍历。
                            if (attachments.any { it.mimeType == DIRECTORY_MIME_TYPE }) {
                                append('\n')
                                append("（标注「目录」的附件只提供路径，内容请用文件工具自行查看）")
                            }
                        }
                        if (rawContent.isBlank()) attachmentText else "${rawContent.trimEnd()}\n\n$attachmentText"
                    } else {
                        rawContent
                    }

                    val images = attachments.mapNotNull { it.toAgentImage() }

                    result.add(
                        AgentMessage.UserMessage(
                            id = e.id,
                            content = finalContent,
                            images = images
                        )
                    )
                }
                MessageRole.ASSISTANT -> {
                    val toolCalls = e.toolCallsJson?.let {
                        runCatching { json.decodeFromString<List<ToolCall>>(boundedJsonForParse(it)) }.getOrNull()
                    }?.filter { it.id in validIds } ?: emptyList()
                    val imageAttachments = e.attachmentsJson?.let {
                        runCatching { json.decodeFromString<List<AgentAttachment>>(boundedJsonForParse(it)) }.getOrNull()
                    }.orEmpty()
                    if (e.content.isNotBlank() || toolCalls.isNotEmpty() || imageAttachments.isNotEmpty()) {
                        val previous = result.lastOrNull()
                        if (
                            e.isContextSummary &&
                            !(previous is AgentMessage.UserMessage && previous.content == CONTEXT_COMPACTION_MARKER)
                        ) {
                            result.add(AgentMessage.UserMessage(content = CONTEXT_COMPACTION_MARKER))
                        }
                        result.add(
                            AgentMessage.AssistantMessage(
                                id = e.id,
                                content = e.content.removePrefix(CONTEXT_SUMMARY_LEGACY_PREFIX).trimStart(),
                                toolCalls = toolCalls,
                                reasoning = e.reasoning ?: "",
                                signature = e.signature ?: "",
                                thinkingBlocksJson = e.thinkingBlocksJson ?: "",
                                inputTokens = e.inputTokens,
                                // 附件里的图片按路径重建 base64（带缓存），供下一轮上下文回放。
                                images = imageAttachments.mapNotNull { it.toAgentImage() }
                            )
                        )
                    }
                }
                MessageRole.TOOL -> {
                    val tcId = e.toolCallId
                    if (tcId != null && tcId in validIds) {
                        result.add(
                            AgentMessage.ToolResultMessage(
                                id = tcId,
                                messageId = e.id,
                                toolName = e.toolName ?: "unknown",
                                result = e.content,
                                images = e.attachmentsJson?.let {
                                    runCatching { json.decodeFromString<List<AgentAttachment>>(boundedJsonForParse(it)) }
                                        .getOrNull()
                                }.orEmpty().mapNotNull { it.toAgentImage() }.ifEmpty { messageArchiveStore.cachedToolImages(e) }
                            )
                        )
                    }
                }
            }
        }
        return result
    }

    private fun AgentAttachment.toAgentImage(): com.aharou.feature.agent.domain.model.AgentImage? {
        if (!isImage || localPath.isBlank()) return null
        val file = java.io.File(localPath)
        if (!file.exists() || !file.isFile || file.length() <= 0) return null
        val resolvedMime = mimeType.ifBlank { "image/jpeg" }
        val key = "$localPath:${file.length()}:${file.lastModified()}"
        // 缓存已命中时直接包裹，无需创建闭包；未命中时返回惰性 AgentImage，
        // 早于 keepNewestImages 窗口的旧历史图片永远不会触发磁盘读取与 Base64 堆分配。
        cachedImageBase64(key)?.let { cached ->
            return com.aharou.feature.agent.domain.model.AgentImage(
                mimeType = resolvedMime,
                base64Data = cached,
                path = containerPath
            )
        }
        return com.aharou.feature.agent.domain.model.AgentImage.lazy(
            mimeType = resolvedMime,
            path = containerPath
        ) {
            loadOrReadImageBase64(file)
        }
    }

    private fun loadOrReadImageBase64(file: java.io.File): String {
        if (!file.exists() || !file.isFile || file.length() <= 0) return ""
        val key = "${file.path}:${file.length()}:${file.lastModified()}"
        cachedImageBase64(key)?.let { return it }
        return try {
            val bytes = file.readBytes()
            val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
            cacheImageBase64(key, base64)
            base64
        } catch (e: Exception) {
            ""
        }
    }
}
