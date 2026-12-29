package com.aharou.feature.agent.domain.suggestion

import android.content.Context
import com.aharou.core.memory.AharouMemoryStore
import com.aharou.feature.agent.domain.prompt.SessionMemoryMode
import com.aharou.feature.agent.domain.prompt.SessionMemoryPolicy
import com.aharou.core.privacy.OutboundMasker
import com.aharou.core.util.MediaRedactor
import com.aharou.core.util.TextSanitizer
import com.aharou.core.util.readFileHead
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.TodoItemDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.TodoItemEntity
import com.aharou.feature.agent.domain.mcp.McpConfigRepository
import com.aharou.feature.agent.domain.mcp.McpManager
import com.aharou.feature.agent.domain.mcp.McpServerStatus
import com.aharou.feature.agent.domain.mcp.McpTool
import com.aharou.feature.agent.domain.memory.isCoreArchiveName
import com.aharou.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import com.aharou.feature.connectors.domain.ConnectorLibrary
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.vault.VaultRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.URI
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Singleton
class SuggestionRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessions: ChatSessionDao,
    private val messages: AgentMessageDao,
    private val todos: TodoItemDao,
    private val mcp: McpManager,
    private val config: McpConfigRepository,
    private val mode: ExecutionModeHolder,
    private val vault: VaultRepository,
    private val memoryStore: AharouMemoryStore,
    private val memoryPolicy: SessionMemoryPolicy,
) {
    data class Material(
        val memorySummary: String = "",
        val memoryLines: List<String> = emptyList(),
        val reminderLines: List<String> = emptyList(),
        val connectorLines: List<String> = emptyList(),
        val transcript: String = "",
        val artifacts: List<Suggestion> = emptyList(),
        val connectedLines: List<String> = emptyList(),
        val connectorIds: Map<String, String> = emptyMap(),
        val todoIds: Map<String, String> = emptyMap(),
    )

    suspend fun collect(sessionId: String?, projectRoot: String?): Material = withContext(Dispatchers.IO) {
        if (sessionId.isNullOrBlank() || projectRoot.isNullOrBlank()) return@withContext Material()
        if (sessions.getById(sessionId)?.workspacePath != projectRoot) return@withContext Material()
        val rows = messages.getMessagesBySessionPaged(sessionId, 40).first()
            .filter { it.isUsable(sessionId) && !it.id.startsWith("care:") }
        val masker = OutboundMasker.create()
        fun clean(text: String, limit: Int): String {
            // 不截断后再匹配凭据：截在私钥中间时，残留的半截可能无法识别。
            if (text.length > 16_384 || text.contains("PRIVATE KEY-----")) return ""
            return TextSanitizer.sanitize(masker.mask(vault.redact(MediaRedactor.redact(text)))).trim().take(limit)
        }
        val conversation = rows.mapNotNull { row ->
            val role = when (row.role) {
                "USER" -> if (!row.content.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) "用户" else null
                "ASSISTANT" -> "助手"
                else -> null
            } ?: return@mapNotNull null
            clean(row.content, 600).takeIf { it.isNotBlank() }?.let { role to it }
        }.takeLast(8)
        val references = rows.asReversed().asSequence().filter { it.role == "TOOL" && it.toolName == "websearch" }
            .mapNotNull { parseElement(it.content) as? JsonObject }.filter { it.text("status") == "success" }
            .flatMap { (((it["data"] as? JsonObject)?.get("results") as? JsonArray).orEmpty()).asSequence() }
            .filterIsInstance<JsonObject>().mapNotNull { item ->
                val uri = runCatching { URI(item.text("url").orEmpty()) }.getOrNull() ?: return@mapNotNull null
                if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) return@mapNotNull null
                val title = item.text("title")?.let { clean(it, 120) }?.replace(Regex("\\s+"), " ").orEmpty()
                if (title.isBlank()) null else "此前检索结果标题（外部资料）：$title"
            }.distinct().take(3).toList()
        val transcript = (references + conversation.map { (role, text) -> "$role：$text" }).joinToString("\n\n")
        val todoIds = todos.getBySessionOnce(sessionId).filter { it.status in setOf("IN_PROGRESS", "PENDING") }
            .sortedWith(compareByDescending<TodoItemEntity> { it.status == "IN_PROGRESS" }
                .thenByDescending { it.priority }.thenByDescending { it.updatedAt })
            .map { clean(it.subject, 160) to it.id }.filter { it.first.isNotBlank() }
            .distinctBy { it.first }.take(4).toMap()
        val tasks = todoIds.keys.toList()
        val topic = (conversation.takeLast(4).map { it.second } + tasks).joinToString("\n")
        val local = mode.currentMode() == ExecutionMode.LOCAL_PROOT
        // 推荐只取项目偏好；仅全局和独立模式都不应从旧工具结果重建项目记忆。
        val memoryMode = memoryPolicy.effectiveMode(sessionId)
        val memories = if (memoryMode != SessionMemoryMode.INDEPENDENT &&
            memoryMode != SessionMemoryMode.GLOBAL_ONLY && memoryStore.isMemoryEnabled()) {
            val preferences = if (local) projectPreferences(File(projectRoot), topic) else emptyList()
            (sessionMemories(rows) + preferences).map { clean(it, 240) }.filter { it.isNotBlank() }.distinct().take(4)
        } else emptyList()
        val statuses = mcp.statusesFor(projectRoot)
        val catalog = ConnectorLibrary.load(context).connectors
        val configured = config.getEffectiveServersFor(projectRoot).associateBy { it.name }
        val connectorIds = mutableMapOf<String, String>()
        val connected = statuses.filter { it.state == McpServerStatus.State.CONNECTED }.mapNotNull { server ->
            val entry = configured[server.name]?.takeIf { it.enabled } ?: return@mapNotNull null
            // 客户端保留完整工具清单，推荐只能引用当前工作区仍启用的那部分。
            val tools = mcp.clientFor(server.name, projectRoot)?.takeIf { it.isOpen }?.tools.orEmpty()
                .filterNot { it.name in entry.disabledTools }
            val connector = catalog.firstOrNull { it.id == server.name }
            val displayName = connector?.name ?: server.name
            val names = tools.associate { McpTool.buildNamespacedName(server.name, it.name) to it.name }
            val used = rows.asReversed().firstNotNullOfOrNull { row ->
                val name = row.toolName?.let(names::get) ?: return@firstNotNullOfOrNull null
                if (row.role != "TOOL") return@firstNotNullOfOrNull null
                val result = parseElement(row.content) as? JsonObject ?: return@firstNotNullOfOrNull null
                if (result.text("status") != "success") return@firstNotNullOfOrNull null
                name to publicMcpTitle(result)
            }
            val relevant = tools.filter { it.name == used?.first || mentioned(topic, it.name) }
            val options = if (relevant.isNotEmpty()) relevant else if (mentioned(topic, displayName) || mentioned(topic, server.name)) tools else emptyList()
            if (options.isEmpty()) null else {
                val capability = options.take(3).joinToString("、") { it.name }
                val evidence = used?.let { (name, title) ->
                    if (title == null) "（当前会话曾成功调用 $name）" else "（$name 返回的公开条目标题：$title）"
                }.orEmpty()
                clean("$displayName：$capability$evidence", 240).takeIf { it.isNotBlank() }?.also { line ->
                    if (connector != null) connectorIds[line] = connector.id
                }
            }
        }.take(3)
        val catalogMatches = catalog.filter { mentioned(topic, it.name) || mentioned(topic, it.id) }
        val notConnected = catalogMatches.filterNot { it.id in configured || statuses.any { status -> status.name == it.id } }
            .take(3).map { app ->
                val line = "${app.name}：${app.about.zh.ifBlank { app.about.en }}"
                connectorIds[line] = app.id
                line
            }
        val artifacts = if (local) {
            suggestionArtifacts(File(projectRoot), sessionId, rows)
        } else emptyList()
        Material(memories.take(2).joinToString("；"), memories, tasks, notConnected, transcript, artifacts, connected, connectorIds, todoIds)
    }

    private fun mentioned(topic: String, name: String) = name.length >= 2 && topic.contains(name, ignoreCase = true)

    // MCP 的成功结果一般是任意文本。只有结构化条目自身明确标为公开才引用标题；绝不从正文、私信或邮件猜摘要。
    private fun publicMcpTitle(result: JsonObject): String? {
        val data = result["data"]
        val payload = if (data is JsonPrimitive) parseElement(data.contentOrNull?.takeIf { it.length <= 16_384 }) else data
        val items = when (payload) {
            is JsonArray -> payload.toList()
            is JsonObject -> listOf(payload) + (payload["results"] as? JsonArray).orEmpty()
            else -> emptyList()
        }
        return items.filterIsInstance<JsonObject>().firstNotNullOfOrNull { item ->
            val public = item.text("visibility") == "public" || item.text("is_public") == "true"
            item.text("title")?.takeIf { public && it.isNotBlank() && it.length <= 160 && it.none(Char::isISOControl) }
        }
    }

    internal suspend fun interests(session: String, root: String, candidates: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (sessions.getById(session)?.workspacePath != root) return@withContext emptyList()
        val rows = messages.getMessagesBySessionPaged(session, 40).first().filter { it.isUsable(session) }
        val masker = OutboundMasker.create()
        fun safe(raw: String): String {
            if (raw.length > 16_384 || raw.contains("PRIVATE KEY-----")) return ""
            return TextSanitizer.sanitize(masker.mask(vault.redact(MediaRedactor.redact(raw)))).take(800)
        }
        val inputs = rows.filter { it.role == "USER" && !it.content.startsWith(BACKGROUND_NOTIFICATION_PREFIX) }
            .map { safe(it.content) }
        val policy = memoryPolicy.effectiveMode(session)
        val prefs = if (policy !in setOf(SessionMemoryMode.INDEPENDENT, SessionMemoryMode.GLOBAL_ONLY)) {
            if (!memoryStore.isMemoryEnabled()) emptyList() else {
                val local = if (mode.currentMode() == ExecutionMode.LOCAL_PROOT)
                    projectPreferences(File(root), (inputs + candidates).joinToString("\n")) else emptyList()
                (local + sessionMemories(rows)).map(::safe)
            }
        } else emptyList()
        inputs + prefs + prefs
    }

    // 项目记忆的 list 会解析全库正文。先用文件名匹配话题，只读少量命中条目的有界文件头；不解析正文或核心档案。
    private fun projectPreferences(root: File, topic: String): List<String> {
        if (!root.isAbsolute || topic.isBlank()) return emptyList()
        val base = runCatching { root.canonicalFile }.getOrNull() ?: return emptyList()
        val dir = File(base, ".aharou/memory")
        if (runCatching { dir.canonicalFile != dir }.getOrDefault(true)) return emptyList()
        val names = dir.list().orEmpty().filter { it.endsWith(".md") && !isCoreArchiveName(it) && !privateName.containsMatchIn(it) }
        return names.mapNotNull { name ->
            val score = name.removeSuffix(".md").split('-', '_').filter { it.length >= 3 }.count { mentioned(topic, it) }
            if (score == 0) null else File(dir, name) to score
        }.filter { (file, _) -> runCatching { file.canonicalFile == file && file.isFile }.getOrDefault(false) }
            .sortedWith(compareByDescending<Pair<File, Int>> { it.second }.thenByDescending { it.first.lastModified() })
            .take(8).mapNotNull { (file, _) ->
                val head = runCatching { readFileHead(file, 4096).toString(Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
                val lines = head.replace("\r\n", "\n").lineSequence().iterator()
                if (!lines.hasNext() || lines.next() != "---") return@mapNotNull null
                val fields = mutableMapOf<String, String>()
                var closed = false
                while (lines.hasNext()) {
                    val line = lines.next()
                    if (line == "---") { closed = true; break }
                    fields[line.substringBefore(':')] = line.substringAfter(':', "").trim()
                }
                if (!closed || fields["type"] != "preference" || fields["pending"] == "true" || fields["avoid"] == "true" || "expires_at" in fields) return@mapNotNull null
                (parseElement(fields["description"]) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            }
    }

    // 只复用当前会话真实写入时的一句话摘要；不采用 read、list 等可能含有敏感原文的返回内容。
    private fun sessionMemories(rows: List<AgentMessageEntity>): List<String> {
        val calls = rows.filter { it.role == "ASSISTANT" && it.toolCallsJson?.contains("\"memory\"") == true }
            .flatMap { row -> (parseElement(row.toolCallsJson) as? JsonArray).orEmpty() }
            .filterIsInstance<JsonObject>().filter { it.text("name") == "memory" }
            .associate { it.text("id") to (it["arguments"] as? JsonObject) }
        val seen = mutableSetOf<String>()
        return rows.asReversed().mapNotNull { row ->
            if (row.role != "TOOL" || row.toolName != "memory" || row.toolCallId.isNullOrBlank()) return@mapNotNull null
            val args = calls[row.toolCallId] ?: (parseElement(row.toolArgs) as? JsonObject) ?: return@mapNotNull null
            val name = args.text("name") ?: return@mapNotNull null
            if (args.text("scope")?.equals("global", ignoreCase = true) == true || isCoreArchiveName(name) || privateName.containsMatchIn(name)) return@mapNotNull null
            if (args.text("action") !in setOf("save", "delete", "edit")) return@mapNotNull null
            if ((parseElement(row.content) as? JsonObject)?.text("status") != "success" || !seen.add(name)) return@mapNotNull null
            if (args.text("action") != "save" || args.text("type") == "event") return@mapNotNull null
            args.text("description")?.takeIf { it.isNotBlank() }?.let { "$name：$it" }
        }
    }

    fun fallback(material: Material): List<Suggestion> = buildList {
        addAll(material.artifacts)
        fun card(title: String, body: String, prompt: String, source: String) = Suggestion(
            id = suggestionId("$source:$prompt"), title = title, body = body, prompt = prompt, source = source,
        )
        material.reminderLines.forEach {
            add(card("跟进当前待办", it, "接着做这项待办：$it", "待办").copy(todoId = material.todoIds[it]))
        }
        material.connectedLines.forEach {
            add(card("使用已连接应用", it, "结合当前任务，说明如何用这些已连接的能力：$it", "已连接应用")
                .copy(connectorId = material.connectorIds[it]))
        }
        material.connectorLines.firstOrNull()?.let {
            add(card("接入一个连接器", it, "帮我接入连接器：${it.substringBefore('：')}", "连接器")
                .copy(connectorId = material.connectorIds[it]))
        }
        material.memoryLines.firstOrNull()?.let { add(card("接着之前的记忆", it, "结合当前任务，看看这条记忆可以怎么用：$it", "记忆")) }
        if (material.transcript.isNotBlank()) {
            val latest = material.transcript.substringAfterLast("\n\n").substringAfter('：').take(100)
            add(card("整理刚才的结论", latest, "结合刚才提到的「$latest」，整理已确定的结论和下一步。", "会话"))
        }
    }
}

private val privateName = Regex("secret|credential|password|token|api[_-]?key|private[_-]?key|密码|令牌|密钥|凭据", RegexOption.IGNORE_CASE)
private fun parseElement(raw: String?) = raw?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
private fun suggestionId(key: String) = UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8)).toString()
private fun AgentMessageEntity.isUsable(owner: String) = sessionId == owner && !isError && error == null &&
    !isCompacted && !isContextExcluded && !isContextSummary && !isCompactionMarker

internal fun suggestionArtifacts(root: File, sessionId: String, rows: List<AgentMessageEntity>): List<Suggestion> {
    if (!root.isAbsolute || sessionId.isBlank()) return emptyList()
    val base = runCatching { root.canonicalFile }.getOrNull()?.takeIf { it.parent != null && it.isDirectory } ?: return emptyList()
    val paths = linkedSetOf<String>()
    fun accept(display: String, local: String? = null) {
        if (!display.startsWith("~/workspace/")) return
        val rel = display.removePrefix("~/workspace/")
        if (rel.any { it.isISOControl() || it == '\\' } || rel.split('/').any { it.isBlank() || it == "." || it == ".." }) return
        runCatching {
            val file = File(base, rel).canonicalFile
            if (!file.toPath().startsWith(base.toPath()) || file == base || !file.isFile) return
            if (local != null && (!File(local).isAbsolute || File(local).canonicalFile != file)) return
            paths.add(file.relativeTo(base).invariantSeparatorsPath)
        }
    }
    for (row in rows.asReversed()) {
        if (!row.isUsable(sessionId)) continue
        val tool = row.role == "TOOL" && row.toolName in setOf("sendFile", "generateImage")
        if (!tool && row.role != "USER" && row.role != "ASSISTANT") continue
        if (!row.attachmentsJson.isNullOrBlank()) {
            if (tool && (parseElement(row.content) as? JsonObject)?.text("status") in setOf("error", "partial")) continue
            row.toUIMessage().attachments.forEach { accept(it.containerPath, it.localPath) }
        } else if (tool && row.toolName == "sendFile") {
            val result = parseElement(row.content) as? JsonObject ?: continue
            if (result.text("status") != "success") continue
            val files = (result["data"] as? JsonObject)?.get("files") as? JsonArray ?: continue
            files.filterIsInstance<JsonObject>().forEach { item -> item.text("path")?.let { accept(it, item.text("local_path")) } }
        }
        if (paths.size >= 3) break
    }
    return paths.take(3).map { path ->
        val name = path.substringAfterLast('/')
        Suggestion(id = suggestionId("$sessionId:$path"), title = name, body = path,
            prompt = "查看本次会话的文件：$name", source = "会话附件", artifactPath = path)
    }
}
