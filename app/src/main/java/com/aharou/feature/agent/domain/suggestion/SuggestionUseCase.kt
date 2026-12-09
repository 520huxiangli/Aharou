package com.aharou.feature.agent.domain.suggestion

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.OneShotProviderFactory
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 把规则候选交给一次性模型改写成贴题的建议卡片；模型不可用或输出不合法就退回规则候选。
 *
 * 与规则整理同一口径：不带工具、不继承主线 system prompt、只做一次补全。模型只负责组织措辞，
 * 不允许编造素材里没有的任务或文件。
 */
@Singleton
class SuggestionComposer @Inject constructor(
    private val oneShotProviderFactory: OneShotProviderFactory,
) {

    /** 模型产出的摘要与卡片；模型不可用时摘要保持规则拼接、卡片用规则候选。 */
    data class ComposeResult(val memorySummary: String, val suggestions: List<Suggestion>)

    suspend fun compose(
        sessionId: String?,
        material: SuggestionRepository.Material,
        fallback: List<Suggestion>,
    ): ComposeResult {
        val fallbackResult = ComposeResult(material.memorySummary, fallback)
        if (material.memoryLines.isEmpty() &&
            material.reminderLines.isEmpty() &&
            material.connectorLines.isEmpty() &&
            material.transcript.isBlank()
        ) {
            return fallbackResult
        }
        val provider = try {
            oneShotProviderFactory.create(sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return fallbackResult
        } ?: return fallbackResult
        currentCoroutineContext().ensureActive()
        val response = try {
            provider.complete(
                systemPrompt = SYSTEM_PROMPT,
                messages = listOf(AgentMessage.UserMessage(content = buildPrompt(material))),
                tools = emptyList(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "建议生成失败：${e.javaClass.simpleName}")
            return fallbackResult
        }
        return parse(response.content) ?: fallbackResult
    }

    private fun buildPrompt(material: SuggestionRepository.Material): String = buildString {
        append("最近的对话：\n")
        append(material.transcript.ifBlank { "（无）" })
        append("\n\n已知记忆：\n")
        append(material.memoryLines.joinToString("\n").ifBlank { "（无）" })
        append("\n\n待跟进的提醒：\n")
        append(material.reminderLines.joinToString("\n").ifBlank { "（无）" })
        append("\n\n尚未接入的连接器：\n")
        append(material.connectorLines.joinToString("\n").ifBlank { "（无）" })
        append("\n\n请先用两句话总结用户最近在做什么（memorySummary），再给出 3 条接下来最值得做的事。")
    }

    private fun parse(content: String): ComposeResult? {
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val raw = runCatching {
            JSON.decodeFromString<RawResult>(content.substring(start, end + 1))
        }.getOrNull() ?: return null
        val suggestions = raw.suggestions
            .filter { it.prompt.isNotBlank() && it.title.isNotBlank() }
            .take(MAX_SUGGESTIONS)
            .map {
                Suggestion(
                    id = stableSuggestionId(it.prompt.trim()),
                    title = it.title.trim(),
                    body = it.body.trim(),
                    prompt = it.prompt.trim(),
                    button = it.button.trim(),
                    source = it.source.trim().ifBlank { "模型" },
                )
            }
            .ifEmpty { null } ?: return null
        return ComposeResult(raw.memorySummary.trim(), suggestions)
    }

    @Serializable
    private data class RawResult(
        val memorySummary: String = "",
        val suggestions: List<RawSuggestion> = emptyList(),
    )

    @Serializable
    private data class RawSuggestion(
        val title: String = "",
        val body: String = "",
        val prompt: String = "",
        val button: String = "",
        val source: String = "",
    )

    private companion object {
        const val TAG = "SuggestionComposer"
        const val MAX_SUGGESTIONS = 3

        val JSON = Json { ignoreUnknownKeys = true; isLenient = true }

        const val SYSTEM_PROMPT = "你在为用户生成「猜你想要」的下一步行动建议。" +
            "只能使用素材里出现过的对话、记忆、提醒和连接器，不得编造任务、文件或未发生的事。" +
            "只输出一个 JSON 对象，不要代码块标记、不要解释，形如 " +
            "{\"memorySummary\":\"两句话总结最近在做什么\",\"suggestions\":[{\"title\":\"短标题\"," +
            "\"body\":\"两三句详情\",\"button\":\"按钮文案，如：帮我整理升级要点\"," +
            "\"prompt\":\"点击后发送给助手的完整句子\",\"source\":\"来源，如：记忆 / 会话 / 提醒 / 连接器\"}]}。"
    }
}

@Singleton
class SuggestionUseCase @Inject constructor(
    private val repository: SuggestionRepository,
    private val composer: SuggestionComposer,
    private val store: SuggestionFeedStore,
    private val githubStars: GitHubStars,
) {
    private data class Running(val enableRevision: Long, val job: Job)
    private val generators = ConcurrentHashMap<SuggestionFeedKey, Mutex>()
    private val running = ConcurrentHashMap<SuggestionFeedKey, Running>()

    fun observe(sessionId: String?, projectRoot: String?): Flow<AboutYouSnapshot> =
        store.observe(SuggestionFeedKey(sessionId, projectRoot))

    suspend fun setEnabled(sessionId: String?, projectRoot: String?, enabled: Boolean): AboutYouSnapshot {
        val key = SuggestionFeedKey(sessionId, projectRoot)
        val snapshot = store.change(key) { feed ->
            if (enabled == feed.enabled) feed else feed.copy(enabled = enabled, enableRevision = feed.enableRevision + 1)
        }
        if (!enabled) running[key]?.takeIf { it.enableRevision < snapshot.enableRevision }?.job?.cancel()
        return snapshot
    }

    /** 只查本地连接器配置，不联网；用于界面提示「还没连 GitHub」。 */
    suspend fun githubAvailable(workspace: String): Boolean = githubStars.isAvailable(workspace)

    /** 打开推荐页时只做轻量发布核对；与生成共用同一节流，不额外调模型。 */
    suspend fun refreshReleases(sessionId: String?, projectRoot: String?, force: Boolean = false) =
        withContext(Dispatchers.IO) {
            if (sessionId.isNullOrBlank() || projectRoot.isNullOrBlank()) return@withContext
            val key = SuggestionFeedKey(sessionId, projectRoot)
            // 与生成共用同一把锁，防止开页与回合结束同时扫描。
            generators.computeIfAbsent(key) { Mutex() }.withLock {
                val feed = store.read(key)
                if (!feed.enabled) return@withLock
                val now = System.currentTimeMillis()
                if (!force && now - feed.lastReleaseCheckAt < AUTO_RELEASE_CHECK_MS) return@withLock
                if (!githubStars.isAvailable(projectRoot)) return@withLock
                if (!scanReleases(key)) {
                    // 失败也记一次时间，避免每次切页都重试；连接器修好后下次打开再试。
                    store.change(key) { if (it.enabled) it.copy(lastReleaseCheckAt = now) else it }
                }
            }
        }

    private suspend fun scanReleases(key: SuggestionFeedKey, enableRevision: Long? = null): Boolean {
        val root = key.projectRoot ?: return false
        val stars = githubStars.read(root) ?: return false
        val observed = mutableMapOf<String, PublicRelease>()
        val empty = mutableSetOf<String>()
        if (!githubStars.isCurrent(root, stars)) return false
        // 星标可能上千条，串行查发布会把开页拖到几分钟；并发上限 6，兼顾速度与限流。
        val probes = coroutineScope {
            val gate = Semaphore(SCAN_CONCURRENCY)
            stars.repos.map { slug ->
                async {
                    gate.withPermit {
                        currentCoroutineContext().ensureActive()
                        slug to githubStars.release(root, slug)
                    }
                }
            }.awaitAll()
        }
        if (!githubStars.isCurrent(root, stars)) return false
        for ((slug, probe) in probes) {
            when (probe) {
                is ReleaseProbe.Found -> observed[slug] = probe.release
                ReleaseProbe.Empty -> empty += slug
                ReleaseProbe.Unknown -> Unit
            }
        }
        val now = System.currentTimeMillis()
        store.change(key) { current ->
            if (current.enabled && (enableRevision == null || current.enableRevision == enableRevision))
                current.withReleases(stars, observed, empty, now).copy(lastReleaseCheckAt = now)
            else current
        }
        return true
    }

    suspend fun feedback(sessionId: String?, projectRoot: String?, id: String, value: Int) =
        store.change(SuggestionFeedKey(sessionId, projectRoot)) { feed ->
            require(value in -1..1)
            val cards = feed.suggestions.map { if (it.id == id) it.copy(feedback = value) else it }
            feed.copy(suggestions = cards.sortedWith(cardOrder))
        }

    /** 点「不感兴趣」：直接移除卡片并记下原因，后续合并不再把它加回来。 */
    suspend fun dismiss(sessionId: String?, projectRoot: String?, id: String, reasons: List<String>) =
        store.change(SuggestionFeedKey(sessionId, projectRoot)) { feed ->
            if (feed.suggestions.none { it.id == id }) feed else feed.copy(
                suggestions = feed.suggestions.filterNot { it.id == id },
                dismissedIds = feed.dismissedIds + id,
                dismissedReasons = (feed.dismissedReasons + reasons.map(String::trim).filter(String::isNotBlank)).takeLast(MAX_DISMISS_REASONS),
            )
        }

    suspend fun generate(
        sessionId: String?,
        projectRoot: String?,
        force: Boolean = false,
        revision: Long? = null,
    ): AboutYouSnapshot = withContext(Dispatchers.IO) {
        val key = SuggestionFeedKey(sessionId, projectRoot)
        val requested = store.read(key)
        if (!requested.enabled || satisfied(requested, force, revision)) return@withContext requested
        generators.computeIfAbsent(key) { Mutex() }.withLock {
            val feed = store.read(key)
            if (!feed.enabled || feed.enableRevision != requested.enableRevision) return@withLock feed
            if (satisfied(feed, force, revision) || (revision == null && feed.generation != requested.generation)) {
                return@withLock feed
            }
            coroutineScope {
                val run = Running(feed.enableRevision, coroutineContext[Job]!!)
                running[key] = run
                try {
                    collectAndMerge(key, feed.enableRevision, revision, force)
                } finally {
                    running.remove(key, run)
                }
            }
        }
    }

    private fun satisfied(feed: AboutYouSnapshot, force: Boolean, revision: Long?) =
        if (revision == null) !force && feed.generation > 0
        else feed.lastSourceRevision?.let { it >= revision } == true

    private suspend fun collectAndMerge(
        key: SuggestionFeedKey, enableRevision: Long, revision: Long?, force: Boolean,
    ): AboutYouSnapshot {
        val beforeCollection = store.read(key)
        if (beforeCollection.enableRevision != enableRevision) return beforeCollection
        // 翻阅旧卡不出网；首次整理、完成回合和手动刷新都要核对星标。
        val scanNow = System.currentTimeMillis()
        if (revision != null || force || scanNow - beforeCollection.lastReleaseCheckAt >= AUTO_RELEASE_CHECK_MS) {
            scanReleases(key, enableRevision)
        }
        val material = repository.collect(key.sessionId, key.projectRoot)
        currentCoroutineContext().ensureActive()
        val beforeModel = store.read(key)
        if (beforeModel.enableRevision != enableRevision) return beforeModel
        val fallback = repository.fallback(material)
        val fingerprint = stableSuggestionId(buildString {
            fun group(values: List<String>) {
                append(values.size).append(';')
                values.forEach { append(it.length).append(':').append(it) }
            }
            group(listOf(material.transcript, material.memorySummary))
            group(material.memoryLines)
            group(material.reminderLines)
            group(material.connectorLines)
            (material.artifacts + fallback).forEach { card ->
                group(listOf(card.artifactPath.orEmpty(), card.source, card.title, card.body, card.prompt, card.button))
            }
        })
        if (!force && beforeModel.materialFingerprint == fingerprint) {
            return store.change(key) { current ->
                if (current.enableRevision == enableRevision && revision != null) current.copy(lastSourceRevision = revision)
                else current
            }
        }
        val composed = composer.compose(key.sessionId, material, fallback)
        currentCoroutineContext().ensureActive()
        val now = System.currentTimeMillis()
        return store.change(key) { current ->
            if (current.enableRevision != enableRevision) return@change current
            val merged = current.suggestions.associateByTo(linkedMapOf()) { it.id }
            val grounded = material.artifacts + fallback.filter { it.source == "已连接应用" }
            for (card in grounded + composed.suggestions) {
                val identity = card.artifactPath?.let { "artifact:$it" }
                    ?: "prompt:${card.prompt.trim().replace(whitespace, " ")}"
                val id = stableSuggestionId(identity)
                if (id in current.dismissedIds) continue
                if (id !in merged) merged[id] = card.copy(id = id, createdAt = now, feedback = 0)
            }
            current.copy(
                suggestions = merged.values.sortedWith(cardOrder),
                memorySummary = composed.memorySummary.ifBlank { material.memorySummary },
                generatedAt = now,
                generation = current.generation + 1,
                lastSourceRevision = revision ?: current.lastSourceRevision,
                materialFingerprint = fingerprint,
            )
        }
    }

    private companion object {
        const val AUTO_RELEASE_CHECK_MS = 5 * 60 * 1000L
        const val SCAN_CONCURRENCY = 6
        const val MAX_DISMISS_REASONS = 50
        val whitespace = Regex("\\s+")
        val cardOrder = compareByDescending<Suggestion> { it.feedback }.thenByDescending { it.createdAt }
    }
}
