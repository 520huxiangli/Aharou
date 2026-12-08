package com.aharou.feature.plugin.runtime

import com.aharou.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aharou.feature.agent.domain.tool.question.AskUserQuestionResult
import com.aharou.feature.agent.domain.tool.question.PendingUserQuestion
import com.aharou.feature.agent.domain.tool.question.QuestionItem
import com.aharou.feature.agent.domain.tool.question.QuestionOption
import com.aharou.feature.agent.domain.tool.question.SingleAnswer
import com.aharou.feature.agent.domain.tool.question.UserQuestionAnswer
import com.aharou.feature.plugin.domain.InstalledPlugin
import com.aharou.feature.plugin.domain.PluginHostException
import com.aharou.feature.plugin.domain.PluginManager
import com.aharou.feature.plugin.domain.session.ExternalSessionSummary
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 插件进程侧的原生结构化问答（`host.sessions.requestQuestion` / `cancelQuestion`）。
 *
 * 展示与作答复用宿主机既有的 [AskUserQuestionManager]（聊天面板已经渲染它的待答问题），
 * 不另造会话链路，也不碰本轮 AI 的运行状态：插件只是向使用者提问，不等同工具授权，
 * 不能批准或绕过任何工具调用。
 *
 * 与 AI 自己调 `ask_user_question` 的关系：共用管理器的 mutex，先到先答、后来者排队，
 * 不互相覆盖；本次等待上限比管理器自己的上限短，到点由本服务先撤卡，免得使用者对着
 * 已经失效的问题作答。
 */
@Singleton
class ExternalSessionQuestionService @Inject constructor(
    private val pluginManager: PluginManager,
    private val store: ExternalSessionStore,
    private val askUserQuestionManager: AskUserQuestionManager
) {

    private data class RequestKey(
        val pluginId: String,
        val pluginVersion: String,
        val sessionId: String,
        val requestId: String
    )

    private enum class Status(val wire: String) {
        ANSWERED("answered"),
        DISMISSED("dismissed"),
        CANCELLED("cancelled"),
        TIMEOUT("timeout")
    }

    private data class Outcome(
        val status: Status,
        val answers: List<SingleAnswer> = emptyList(),
        val reason: String? = null
    )

    private class Entry(
        val localId: String,
        val key: RequestKey,
        val questions: List<QuestionItem>
    ) {
        var outcome: Outcome? = null
        var waiting: Job? = null
        /** 等待信号的把手：撤回/会话丢失时先唤醒等待协程，不让它挂到超时。 */
        var signal: CompletableDeferred<UserQuestionAnswer?>? = null
    }

    private class Completed(
        val status: Status,
        val reason: String?,
        val completedAt: Long
    )

    private val lock = Any()
    private val pendingById = LinkedHashMap<String, Entry>()
    private val pendingByKey = HashMap<RequestKey, Entry>()
    private val completedByKey = LinkedHashMap<RequestKey, Completed>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        // 会话被删除/替换、插件停用或改版本时主动撤卡，不依赖调用方每一条路径都记得回调。
        scope.launch { store.groups.collect { runCatching { revokeMissingSessions() } } }
        scope.launch { pluginManager.plugins.collect { revokeStalePlugins(it) } }
    }

    /**
     * 插件进程侧发起问题并挂起等待使用者回答。相同 requestId 在途时以 `REQUEST_EXISTS` 拒绝；
     * 已终态的重试返回 `already_resolved`，不重新出卡，也不重发答案。
     */
    suspend fun requestQuestion(pluginId: String, params: JsonObject): JsonElement {
        val plugin = requireActivePlugin(pluginId)
        val requestId = requireRequestId(params)
        val questions = parseQuestions(params["questions"])
        val timeoutMs = parseTimeoutMs(params)
        val session = resolveOwnedSession(plugin, params)
        val key = RequestKey(pluginId, session.pluginVersion, session.id, requestId)

        var entry: Entry? = null
        var completed: Completed? = null
        synchronized(lock) {
            pruneCompletedLocked()
            if (pendingByKey[key] != null) {
                throw PluginHostException("REQUEST_EXISTS", "question request is already waiting: $requestId")
            }
            completed = completedByKey[key]
            if (completed == null) {
                if (pendingById.size >= MAX_PENDING_TOTAL) {
                    throw PluginHostException("QUESTION_LIMIT", "too many pending questions")
                }
                entry = Entry(
                    localId = LOCAL_ID_PREFIX + UUID.randomUUID(),
                    key = key,
                    questions = questions
                ).also {
                    pendingById[it.localId] = it
                    pendingByKey[key] = it
                }
            }
        }

        completed?.let { return replayJson(key, it) }
        val target = entry ?: throw PluginHostException("INTERNAL_ERROR", "question request was not registered")
        val outcome = try {
            awaitAnswer(target, timeoutMs)
        } catch (e: CancellationException) {
            // 调用方（插件进程/流）断了：撤卡并记终态，同 requestId 的重试能拿到明确结果。
            val settled = completeEntry(target, Outcome(Status.CANCELLED, reason = REASON_CALLER_CANCELLED))
            settlePanel(target)
            if (settled.reason != REASON_CALLER_CANCELLED) {
                // 已经被撤回/会话丢失抢先终结：把那个终态原样回给调用方，别让异常吞掉结果。
                return resultJson(key, settled)
            }
            throw e
        }
        return resultJson(key, outcome)
    }

    /** 插件侧撤回问题。已答/已超时的问题不会被覆盖，重复撤回只返回原终态。 */
    fun cancelQuestion(pluginId: String, params: JsonObject): JsonElement {
        val plugin = requireActivePlugin(pluginId)
        val requestId = requireRequestId(params)
        val session = resolveOwnedSession(plugin, params)
        val key = RequestKey(pluginId, session.pluginVersion, session.id, requestId)

        val cancelledEntry = synchronized(lock) {
            pruneCompletedLocked()
            pendingByKey[key]?.also {
                completeEntryLocked(it, Outcome(Status.CANCELLED, reason = REASON_REMOTE_CANCEL))
            }
        }
        val status = synchronized(lock) {
            cancelledEntry?.key?.let { completedByKey[it]?.status } ?: completedByKey[key]?.status
        }
        if (cancelledEntry != null) {
            settlePanel(cancelledEntry)
        }
        return buildJsonObject {
            put("requestId", requestId)
            put("sessionId", session.id)
            put("status", status?.wire ?: "not_found")
            put("cancelled", cancelledEntry != null)
        }
    }

    /** 会话被移除/替换后撤销它的待答问题；来源身份已消失的问题没有合法交付对象。 */
    fun revokeMissingSessions(reason: String = REASON_SESSION_LOST) {
        val valid = store.groups.value.flatMap { it.sessions }.mapTo(HashSet()) { it.id }
        val revoked = synchronized(lock) {
            val missing = pendingById.values.filter { it.key.sessionId !in valid }
            missing.map { entry ->
                completeEntryLocked(entry, Outcome(Status.CANCELLED, reason = reason))
                entry
            }.also {
                completedByKey.keys.removeAll { it.sessionId !in valid }
            }
        }
        revoked.forEach { entry -> settlePanel(entry) }
    }

    /** 单个会话被删除或改挂来源时撤销；[sessionId] 为 composite id。 */
    fun revokeSession(sessionId: String, reason: String = REASON_SESSION_LOST) {
        val revoked = synchronized(lock) {
            pendingById.values.filter { it.key.sessionId == sessionId }.map { entry ->
                completeEntryLocked(entry, Outcome(Status.CANCELLED, reason = reason))
                entry
            }.also { completedByKey.keys.removeAll { it.sessionId == sessionId } }
        }
        revoked.forEach { entry -> settlePanel(entry) }
    }

    /** 插件停用/卸载/重装时撤销它全部待答问题，终态缓存一并清掉。 */
    fun revokePlugin(pluginId: String, reason: String = REASON_PLUGIN_INACTIVE) {
        val revoked = synchronized(lock) {
            pendingById.values.filter { it.key.pluginId == pluginId }.map { entry ->
                completeEntryLocked(entry, Outcome(Status.CANCELLED, reason = reason))
                entry
            }.also { completedByKey.keys.removeAll { it.pluginId == pluginId } }
        }
        revoked.forEach { entry -> settlePanel(entry) }
    }

    private fun revokeStalePlugins(plugins: List<InstalledPlugin>) {
        val active = plugins.filter { it.isActive }
            .associate { it.id to it.manifest?.version?.toString() }
        val stale = synchronized(lock) {
            val entries = pendingById.values.filter { entry ->
                val version = active[entry.key.pluginId]
                version == null || version != entry.key.pluginVersion
            }
            entries.forEach { entry ->
                val reason = if (active[entry.key.pluginId] == null) REASON_PLUGIN_INACTIVE else REASON_PLUGIN_CHANGED
                completeEntryLocked(entry, Outcome(Status.CANCELLED, reason = reason))
            }
            completedByKey.keys.removeAll { active[it.pluginId] == null }
            entries
        }
        stale.forEach { entry -> settlePanel(entry) }
    }

    /**
     * 把问题交给宿主机面板并等答案。管理器内部自己排队（mutex），这里的 [timeoutMs] 更短，
     * 到点先撤；撤卡靠取消等待协程（管理器在取消时会清掉自己的面板状态）加一次 resolve 兜底。
     */
    private suspend fun awaitAnswer(entry: Entry, timeoutMs: Long): Outcome {
        val deferred = CompletableDeferred<UserQuestionAnswer?>()
        val waiting = scope.launch {
            val question = PendingUserQuestion(
                id = entry.localId,
                questions = entry.questions,
                // 外部会话不是本地会话：不带 sessionId，免得通知把使用者带到不存在的会话。
                sessionId = ""
            )
            when (val result = askUserQuestionManager.awaitAnswer(question)) {
                is AskUserQuestionResult.Answered -> deferred.complete(result.answer)
                is AskUserQuestionResult.Timeout -> deferred.complete(null)
            }
        }
        synchronized(lock) {
            entry.outcome?.let {
                waiting.cancel()
                return it
            }
            entry.signal = deferred
            entry.waiting = waiting
        }
        val answer = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (e: CancellationException) {
            waiting.cancel()
            synchronized(lock) { entry.outcome }?.let { return it }
            throw e
        } finally {
            synchronized(lock) {
                if (entry.waiting === waiting) entry.waiting = null
                if (entry.signal === deferred) entry.signal = null
            }
        }
        if (answer == null) {
            // 超时，或被撤回/会话丢失提前唤醒：已终结的直接返回那个终态。
            synchronized(lock) { entry.outcome }?.let { return it }
            settlePanel(entry)
            return completeEntry(entry, Outcome(Status.TIMEOUT))
        }
        val answers = answer.answers.filter { it.question.isNotBlank() || it.selected.isNotEmpty() }
        val outcome = if (answers.isEmpty()) {
            // 使用者点「跳过」：等同上游的 dismissed，插件据此收手而不是当成已答。
            Outcome(Status.DISMISSED)
        } else {
            Outcome(Status.ANSWERED, answers)
        }
        return completeEntry(entry, outcome)
    }

    /** 清掉面板上还挂着的那张卡；没上屏的卡片由等待协程的取消负责不让它出现。 */
    private fun dismissFromPanel(localId: String) {
        askUserQuestionManager.resolve(localId, UserQuestionAnswer(emptyList()))
    }

    /** 终态已写入后唤醒等待方、撤卡：撤回/会话丢失不必等满超时。 */
    private fun settlePanel(entry: Entry) {
        entry.signal?.complete(null)
        entry.waiting?.cancel()
        dismissFromPanel(entry.localId)
    }

    private fun completeEntry(entry: Entry, outcome: Outcome): Outcome =
        synchronized(lock) { completeEntryLocked(entry, outcome) }

    /** 只有第一次推进到终态才生效；撤回与超时同时到达时以先到者为准。 */
    private fun completeEntryLocked(entry: Entry, outcome: Outcome): Outcome {
        entry.outcome?.let { return it }
        entry.outcome = outcome
        pendingById.remove(entry.localId)
        pendingByKey.remove(entry.key)
        completedByKey[entry.key] = Completed(outcome.status, outcome.reason, System.currentTimeMillis())
        trimCompletedLocked()
        return outcome
    }

    private fun pruneCompletedLocked() {
        val cutoff = System.currentTimeMillis() - COMPLETED_TTL_MS
        completedByKey.entries.removeAll { it.value.completedAt < cutoff }
        trimCompletedLocked()
    }

    private fun trimCompletedLocked() {
        while (completedByKey.size > MAX_COMPLETED) {
            val eldest = completedByKey.keys.firstOrNull() ?: return
            completedByKey.remove(eldest)
        }
    }

    private fun requireActivePlugin(pluginId: String): InstalledPlugin {
        pluginManager.ensureLoaded()
        return pluginManager.plugins.value.firstOrNull { it.id == pluginId && it.isActive }
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin is not active: $pluginId")
    }

    /** `sessionId` 必须是已登记的 composite id，且来源、版本都归当前插件所有。 */
    private fun resolveOwnedSession(plugin: InstalledPlugin, params: JsonObject): ExternalSessionSummary {
        val requested = (params["sessionId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw PluginHostException("PARAM_INVALID", "sessionId is required")
        if (!requested.contains('|')) {
            throw PluginHostException("PARAM_INVALID", "sessionId must be a composite external session id")
        }
        val summary = store.findSession(requested)
            ?: throw PluginHostException("SESSION_NOT_FOUND", "session not found: $requested")
        if (summary.pluginId != plugin.id) {
            throw PluginHostException("SESSION_FORBIDDEN", "session does not belong to plugin ${plugin.id}")
        }
        val manifest = plugin.manifest
            ?: throw PluginHostException("PLUGIN_INACTIVE", "plugin manifest is not readable: ${plugin.id}")
        if (summary.pluginVersion != manifest.version.toString()) {
            throw PluginHostException("SESSION_FORBIDDEN", "session was registered by another plugin version")
        }
        if (manifest.sessions.none { summary.sourceKey.endsWith(":${it.id}") }) {
            throw PluginHostException(
                "SESSION_FORBIDDEN",
                "session source is not declared by plugin ${plugin.id}"
            )
        }
        if (summary.id != ExternalSessionSummary.compositeId(summary.sourceKey, summary.sessionId)) {
            throw PluginHostException("SESSION_FORBIDDEN", "session source does not match its id")
        }
        return summary
    }

    private fun requireRequestId(params: JsonObject): String {
        val raw = (params["requestId"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw PluginHostException("PARAM_INVALID", "requestId is required")
        if (raw.length > MAX_REQUEST_ID_CHARS) {
            throw PluginHostException("PARAM_INVALID", "requestId is too long (max $MAX_REQUEST_ID_CHARS chars)")
        }
        return raw
    }

    private fun parseTimeoutMs(params: JsonObject): Long {
        val raw = (params["timeoutMs"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: return DEFAULT_TIMEOUT_MS
        // 太短来不及作答，太长会把插件进程一直挂住；两侧都收紧。
        return raw.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
    }

    private fun parseQuestions(element: JsonElement?): List<QuestionItem> {
        val array = element as? JsonArray
            ?: throw PluginHostException("PARAM_INVALID", "questions must be an array")
        if (array.isEmpty()) throw PluginHostException("PARAM_INVALID", "questions must not be empty")
        if (array.size > MAX_QUESTIONS) {
            throw PluginHostException("PARAM_INVALID", "too many questions (max $MAX_QUESTIONS)")
        }
        return array.mapIndexed { index, item ->
            val obj = item as? JsonObject
                ?: throw PluginHostException("PARAM_INVALID", "questions[$index] must be an object")
            val path = "questions[$index]"
            val question = requireText(obj, "question", path, MAX_QUESTION_CHARS)
            val header = optionalText(obj, "header", path, MAX_HEADER_CHARS).orEmpty()
            val options = parseOptions(obj["options"], path)
            val multiSelect = (obj["multiSelect"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                ?: false
            QuestionItem(question = question, header = header, options = options, multiSelect = multiSelect)
        }
    }

    private fun parseOptions(element: JsonElement?, path: String): List<QuestionOption> {
        val array = element as? JsonArray
            ?: throw PluginHostException("PARAM_INVALID", "$path.options must be an array")
        if (array.size !in MIN_OPTIONS..MAX_OPTIONS) {
            throw PluginHostException(
                "PARAM_INVALID",
                "$path.options must contain $MIN_OPTIONS-$MAX_OPTIONS items"
            )
        }
        return array.mapIndexed { index, item ->
            val obj = item as? JsonObject
                ?: throw PluginHostException("PARAM_INVALID", "$path.options[$index] must be an object")
            val optionPath = "$path.options[$index]"
            QuestionOption(
                label = requireText(obj, "label", optionPath, MAX_OPTION_LABEL_CHARS),
                description = optionalText(obj, "description", optionPath, MAX_OPTION_DESCRIPTION_CHARS).orEmpty()
            )
        }
    }

    private fun requireText(obj: JsonObject, key: String, path: String, maxChars: Int): String =
        optionalText(obj, key, path, maxChars)
            ?: throw PluginHostException("PARAM_INVALID", "$path.$key is required")

    private fun optionalText(obj: JsonObject, key: String, path: String, maxChars: Int): String? {
        val raw = obj[key] ?: return null
        if (raw is JsonNull) return null
        val primitive = raw as? JsonPrimitive
        if (primitive == null || !primitive.isString) {
            throw PluginHostException("PARAM_INVALID", "$path.$key must be a string")
        }
        val text = primitive.content.trim()
        if (text.length > maxChars) {
            throw PluginHostException("PARAM_INVALID", "$path.$key is too long (max $maxChars chars)")
        }
        return text.takeIf { it.isNotEmpty() }
    }

    private fun resultJson(key: RequestKey, outcome: Outcome): JsonElement = buildJsonObject {
        put("requestId", key.requestId)
        put("sessionId", key.sessionId)
        put("status", outcome.status.wire)
        when (outcome.status) {
            Status.ANSWERED -> put("answers", JsonArray(outcome.answers.map { answer ->
                buildJsonObject {
                    put("question", answer.question)
                    put("selected", JsonArray(answer.selected.map { JsonPrimitive(it) }))
                    answer.customText?.let { put("customText", it) }
                }
            }))
            Status.DISMISSED, Status.TIMEOUT -> Unit
            Status.CANCELLED -> outcome.reason?.let { put("reason", it) }
        }
    }

    private fun replayJson(key: RequestKey, completed: Completed): JsonElement = buildJsonObject {
        put("requestId", key.requestId)
        put("sessionId", key.sessionId)
        put("status", "already_resolved")
        put("previousStatus", completed.status.wire)
        completed.reason?.let { put("reason", it) }
    }

    private companion object {
        const val LOCAL_ID_PREFIX = "extq-"
        const val MAX_QUESTIONS = 4
        const val MIN_OPTIONS = 2
        const val MAX_OPTIONS = 4
        const val MAX_QUESTION_CHARS = 2000
        const val MAX_HEADER_CHARS = 40
        const val MAX_OPTION_LABEL_CHARS = 120
        const val MAX_OPTION_DESCRIPTION_CHARS = 500
        const val MAX_REQUEST_ID_CHARS = 128
        const val MAX_PENDING_TOTAL = 32
        const val MAX_COMPLETED = 128
        const val COMPLETED_TTL_MS = 60_000L
        const val MIN_TIMEOUT_MS = 5_000L
        const val MAX_TIMEOUT_MS = 10 * 60_000L
        const val DEFAULT_TIMEOUT_MS = 5 * 60_000L

        const val REASON_REMOTE_CANCEL = "cancelled_by_plugin"
        const val REASON_CALLER_CANCELLED = "caller_cancelled"
        const val REASON_SESSION_LOST = "session_lost"
        const val REASON_PLUGIN_INACTIVE = "plugin_inactive"
        const val REASON_PLUGIN_CHANGED = "plugin_changed"
    }
}
