package com.aharou.feature.agent.domain.memory

import com.aharou.core.memory.MemoryUsageStore
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.memory.MemoryType
import com.aharou.feature.agent.domain.model.isExplicitContinuation
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import javax.inject.Inject
import kotlin.math.ln
import javax.inject.Singleton

@Singleton
class MemoryRepository @Inject constructor(
    private val globalMemorySource: GlobalMemorySource,
    private val executionModeHolder: ExecutionModeHolder,
    private val containerInstaller: ContainerInstaller,
    private val projectAicodeRoot: ProjectAharouRoot,
    private val memoryUsageStore: MemoryUsageStore
) {
    /** 按当前会话 projectRoot 创建项目级数据源（内部按执行模式决定存储位置）。 */
    private fun projectSource(projectRoot: String) =
        ProjectMemorySource(projectRoot, executionModeHolder, containerInstaller, projectAicodeRoot)

    /** 扫描并聚合全局和项目级的 memory。同名 memory 项目级优先。 */
    fun listMemories(projectRoot: String?, scope: MemoryScope? = null): List<Memory> =
        fullView(readScope(projectRoot, scope), scope).toList()

    private fun readScope(projectRoot: String?, scope: MemoryScope?): List<Memory> =
        if (scope != null) listMemoriesInScope(scope, projectRoot) else
            listMemoriesInScope(MemoryScope.GLOBAL, projectRoot) + listMemoriesInScope(MemoryScope.PROJECT, projectRoot)

    private fun fullView(memories: List<Memory>, scope: MemoryScope?): Collection<Memory> =
        if (scope != null) memories else memories.associateBy { it.name.lowercase() }.values

    fun listMemoriesInScope(scope: MemoryScope, projectRoot: String?): List<Memory> =
        when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.listMemories()
            MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }
                ?.let { projectSource(it).listMemories() } ?: emptyList()
        }.filterNot { it.name.startsWith("LOG-") }

    fun findMemory(name: String, projectRoot: String?, scope: MemoryScope? = null): Memory? {
        fun matches(target: MemoryScope) = MemorySource.named(listMemoriesInScope(target, projectRoot), name)
        if (scope != null) return matches(scope).singleOrNull()
        val project = matches(MemoryScope.PROJECT)
        return if (project.isEmpty()) matches(MemoryScope.GLOBAL).singleOrNull() else project.singleOrNull()
    }

    /**
     * 当前作用域（全局 + 项目，去重后）的记忆总条数。
     *
     * 供注入清单末尾的规模反馈：清单有 60 条硬上限，模型得知道它看到的只是一部分抽样，
     * 其余条目要靠 memory(action=search) 取回。
     */
    fun countMemories(projectRoot: String?): Int = listMemories(projectRoot).size

    /**
     * 专供系统提示词注入的清单：在 [listMemories] 基础上做「相关度排序 + 降级遗忘 + 有界截断」。
     *
     * 与 [listMemories] 分开，是因为后者还供 `memory(action=list)` 用——那里必须给出**完整**视图，
     * 否则截掉的条目模型连名字都看不到，也就无从 `read` 取回，等于真丢了。
     * 注入这条路则相反：只增不减的记忆每轮都挤占上下文，必须会忘。
     *
     * 遗忘只降级不删除：文件原样留着，模型需要时仍能 read/edit/delete。
     *
     * 排序（[query] 非空时）按与当前任务的相关度降序，权重这么定的理由：
     * - 对记忆的 keywords / name / description 做纯字符串命中计数，不引入分词或向量库；
     * - keywords 是专为检索抽取的短词，噪音最低，命中权重最高（3）；name 是人工起的稳定
     *   标识，次之（2）；description 是散文，越长的描述越容易碰巧命中，故权重最低（1）且
     *   单条命中数封顶，避免长描述凭字数压过精心填写的 keywords；
     * - 中文没有空格分词，一段 CJK 短语整串几乎不可能原样出现在用户句子里，故对 CJK 词额外
     *   拆成字符二元组（bigram）参与命中，让「代码调研」这类词在「帮我做代码调研」里也能命中；
     * - 空查询供盘点使用；有查询时只有身份与核心档案可以零命中入围。
     * 同分再比较取用次数、最近使用时间、修改时间和名称。
     */
    fun listMemoriesForPrompt(
        projectRoot: String?,
        query: String? = null,
        // 默认只取注入上限：超过上限的条目本来就不会进系统提示。
        // 「常驻预算盘点」这类统计要传大值，否则只能看到被截断后的那一截，
        // 数出来的 identity 条数会远小于实际（曾经只报出 7 条而实际 18 条）。
        limit: Int = MAX_INJECTED_MEMORIES,
        allowedScope: MemoryScope? = null
    ): List<Memory> = promptSnapshot(projectRoot, query, limit, allowedScope).memories

    internal data class PromptSnapshot(val memories: List<Memory>, val totalInScope: Int, val validThrough: Long)

    private class TimedMemory(val memory: Memory, val validThrough: Long)

    internal fun promptSnapshot(
        projectRoot: String?,
        query: String? = null,
        limit: Int = MAX_INJECTED_MEMORIES,
        allowedScope: MemoryScope? = null,
        now: Long = System.currentTimeMillis(),
    ): PromptSnapshot {
        val raw = readScope(projectRoot, allowedScope)
        val totalInScope = fullView(raw, allowedScope).size
        // 先排除不能注入的条目，再按名称覆盖，否则全局正式条目可能被无效项目条目遮住。
        val eligible = raw.mapNotNull { memory ->
            if (!memory.type.injected || (memory.pending && !isLocalSideConflict(memory))) return@mapNotNull null
            if (memory.description.isBlank() && memory.content.isBlank() && !isCoreArchiveName(memory.name)) return@mapNotNull null
            val ttl = ttlDeadline(memory)
            if (now > ttl) return@mapNotNull null
            val stale = staleDeadline(memory)
            if (now > stale) null else TimedMemory(memory, minOf(ttl, stale))
        }
        val active = if (allowedScope != null) eligible else {
            val merged = LinkedHashMap<String, TimedMemory>(eligible.size)
            for (entry in eligible) {
                val key = entry.memory.name.lowercase()
                // 本机同步冲突仍生效，但不能覆盖已确认的同名条目。
                if (entry.memory.pending && merged[key]?.memory?.pending == false) continue
                merged[key] = entry
            }
            merged.values
        }
        // 未命中或被截断的候选仍影响词频和同名覆盖，不能只看最终渲染的条目。
        val validThrough = active.minOfOrNull { it.validThrough } ?: Long.MAX_VALUE
        val normalizedQuery = query?.trim()?.lowercase().orEmpty()
        val memories = active.map { it.memory }
            // 先算一次分再排序：写在 comparator 里会随比较次数反复重算、反复切词。
            // 打分依赖全库的词频统计（IDF），所以先把候选集整好、算一次文档频数，再逐条打分。
            .let { candidates ->
                val frequencies = if (normalizedQuery.isEmpty()) emptyMap() else documentFrequencies(candidates)
                candidates.mapNotNull { memory ->
                    val relevance = relevanceScore(memory, normalizedQuery, candidates.size, frequencies)
                    val pinned = memory.type == MemoryType.IDENTITY || isCoreArchiveName(memory.name)
                    if (!pinned && normalizedQuery.isNotEmpty() && relevance == 0.0) return@mapNotNull null
                    val usageScope = memory.usageScopeKey()
                    val usageCount = memoryUsageStore.useCount(usageScope, memory.name)
                    val lastUsed = memoryUsageStore.lastUsedAt(usageScope, memory.name)
                    PromptCandidate(memory, pinned, relevance, usageCount, lastUsed)
                }
            }
            .sortedWith(
                compareByDescending<PromptCandidate> { it.pinned }
                    .thenByDescending { it.relevance }
                    .thenByDescending { it.usageCount }
                    .thenByDescending { it.lastUsedAt }
                    .thenByDescending { it.memory.file?.lastModified() ?: 0L }
                    .thenBy { it.memory.name.lowercase() }
            )
            .take(limit)
            .map { it.memory }
        return PromptSnapshot(memories, totalInScope, validThrough)
    }

    /** 注入候选：一条记忆 + 它的相关度与使用证据（次数/最近一次）。 */
    private class PromptCandidate(
        val memory: Memory,
        val pinned: Boolean,
        val relevance: Double,
        val usageCount: Int,
        val lastUsedAt: Long,
    )

    /** 注入清单条数上限，供 stats 等只读展示引用，避免两处写死不一致。 */
    fun injectedMemoryLimit(): Int = MAX_INJECTED_MEMORIES

    /**
     * 短期记忆是否已过期。取不到过期时间时视为永久——宁可多注入也不能把长期知识误判成过期。
     */
    internal fun isExpired(memory: Memory): Boolean = System.currentTimeMillis() > ttlDeadline(memory)

    private fun ttlDeadline(memory: Memory): Long = memory.expiresAt?.takeIf { it > 0L } ?: Long.MAX_VALUE

    /**
     * 判定一条记忆是否已「遗忘」（长期未改动）。
     *
     * 核心档案（名字含 CORE / GLOBAL）永远保留——它们承载的正是「长期不变的约定」，
     * 长期不动是正常状态，被降级等于用户丢了自己的全局偏好。
     * 取不到文件或时间戳时保守保留，宁可多注入也不误伤。
     */
    private fun staleDeadline(memory: Memory): Long {
        if (isCoreArchiveName(memory.name) || memory.type == MemoryType.IDENTITY) return Long.MAX_VALUE
        val lastModified = memory.file?.lastModified()?.takeIf { it > 0L } ?: return Long.MAX_VALUE
        // 被频繁取用、只是内容没改的条目不算陈旧：判断依据取「修改」与「取用」中更近的一次。
        val lastUsed = memoryUsageStore.lastUsedAt(memory.usageScopeKey(), memory.name)
        return maxOf(lastModified, lastUsed).coerceAtMost(Long.MAX_VALUE - STALE_MEMORY_MILLIS) + STALE_MEMORY_MILLIS
    }

    /**
     * 记忆与当前任务的相关度。
     *
     * 在「命中计数 × 字段权重」的基础上再乘词的稀有度（IDF）：常见词（「记忆」「项目」）几乎每条都有，
     * 命中它说明不了什么；专有词（「PRoot」「bge-m3」）只出现在少数条目里，命中它才是强信号。
     * 单用命中计数时这两者等价，清单就会被通用条目挤满。
     *
     * 最后再乘时间衰减（见 [recencyFactor]）：近期改动过的更可能仍然有效，命中再强也抵不过时效。
     *
     * [total] 为候选条目总数，[frequencies] 为 term → 文档频数（见 [documentFrequencies]）。
     */
    private fun relevanceScore(
        memory: Memory,
        query: String,
        total: Int,
        frequencies: Map<String, Int>
    ): Double {
        if (query.isEmpty()) return 0.0
        val termIndex = termIndexOf(memory)
        var score = weightedHits(termIndex.keywordTerms, query, total, frequencies) * KEYWORD_HIT_WEIGHT
        score += weightedHits(termIndex.nameTerms, query, total, frequencies) * NAME_HIT_WEIGHT
        // description 命中数封顶：散文越长越容易碰巧命中，不封顶会让它压过 keywords。
        score += weightedHits(
            termIndex.descriptionTerms, query, total, frequencies, MAX_DESCRIPTION_HITS
        ) * DESCRIPTION_HIT_WEIGHT
        return score * recencyFactor(memory)
    }

    /** [terms] 取出现在 [query] 里的词，按稀有度（IDF）降序累加，最多 [cap] 个。 */
    private fun weightedHits(
        terms: Set<String>,
        query: String,
        total: Int,
        frequencies: Map<String, Int>,
        cap: Int = Int.MAX_VALUE
    ): Double =
        terms
            .filter { it in query }
            .map { idf(it, total, frequencies) }
            .sortedDescending()
            .take(cap)
            .sum()

    /** 平滑 IDF：出现越少的词权重越高，下限 1.0（常见词仍保有一份基础分，不至于归零）。 */
    private fun idf(term: String, total: Int, frequencies: Map<String, Int>): Double =
        ln((total + 1.0) / ((frequencies[term] ?: 0) + 1.0)) + 1.0

    /**
     * 每个可命中词出现在多少条记忆里：IDF 的原料。同一个词在一条记忆里出现多次只计一次。
     *
     * [includeContent] 为 false 时只统计元信息（供注入排序与相似度），为 true 时统计全字段
     * （供 `searchMemories`），避免只在正文出现的常见词因为未进频次表而拿到虚高的满分 IDF。
     */
    private fun documentFrequencies(
        memories: List<Memory>,
        includeContent: Boolean = false
    ): Map<String, Int> {
        val frequencies = HashMap<String, Int>()
        for (memory in memories) {
            val termIndex = termIndexOf(memory)
            val terms = if (includeContent) termIndex.allTerms else termIndex.metadataTerms
            for (term in terms) frequencies[term] = (frequencies[term] ?: 0) + 1
        }
        return frequencies
    }

    /**
     * 两段文本是否已经不在讲同一件事。
     *
     * 用于注入清单的缓存失效：清单按会话缓存（保 KV 缓存），但话题换掉后旧清单就该让位，
     * 否则上一话题算出来的记忆会长期占着位置，新话题相关的条目永远进不来。
     * 判据是切词后的重叠系数（交集 / 较短一侧），对「任务从改 A 变成改 B」这类换题敏感。
     * 空输入和明确的延续语不换题，单独一个实义词也可能是新的主题。
     */
    fun isTopicDrift(previous: String, current: String): Boolean {
        if (current.isBlank() || isExplicitContinuation(current)) return false
        val next = termsOf(current).toHashSet()
        if (next.isEmpty()) return false
        if (previous.isBlank()) return true
        val prev = termsOf(previous).toHashSet()
        if (prev.isEmpty()) return true
        val overlap = prev.count { it in next }.toDouble() / minOf(prev.size, next.size)
        return overlap < TOPIC_DRIFT_THRESHOLD
    }

    /**
     * 把一段文本切成可命中的短词：先整体取出 IP / 域名 / 路径 / 端口（这些串被拆开就再也对不上），
     * 再按「非字母数字」切分并小写；纯 CJK 的词额外展开成字符
     * 二元组（bigram），弥补中文无空格分词——整串 CJK 词几乎不会原样出现在用户输入里，
     * bigram 才是能对上的最小单位。单字与停用词噪音太大，直接丢弃。
     */
    internal fun termsOf(text: String): List<String> = rawTermsOf(text) + bigramsOf(text)

    /**
     * 原始词：实体串 + 按「非字母数字」切分，并进一步拆开中英混排（如 `Git推送`）与驼峰标识
     * （如 `MemorySyncManager`）后的词。
     *
     * 检索噪音就靠这个区分——用户输的整串中文词几乎不会原样出现在条目里，能对上的只有
     * bigram 碎片（「完全生僻词」撞上「完全」），所以只有原始词命中才算真匹配。
     */
    private fun rawTermsOf(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val terms = LinkedHashSet<String>()
        terms += MemoryEntities.extract(text)
        for (raw in TERM_SPLIT.split(text)) {
            if (raw.isEmpty()) continue
            val lower = raw.lowercase()
            if (lower.length >= MIN_TERM_LENGTH && lower !in STOP_WORDS) {
                terms += lower
            }
            for (segment in segmentMixedToken(raw)) {
                val segLower = segment.lowercase()
                if (segLower.length >= MIN_TERM_LENGTH && segLower !in STOP_WORDS) {
                    terms += segLower
                }
                // 长句不带标点时整串连在一起，带疑问或连接虚词后缀会把 coverageOf 稀释到阈值以下；
                // 按功能虚词拆出核心实词子段，保留原串兼容精确匹配，同时让实词片段能独立命中。
                if (segLower.length >= CJK_PHRASE_SPLIT_MIN_LENGTH && segLower.all { isCjk(it) }) {
                    for (part in CJK_FUNCTION_SPLIT.split(segLower)) {
                        if (part.length >= MIN_TERM_LENGTH && part !in STOP_WORDS) {
                            terms += part
                        }
                    }
                }
            }
        }
        return terms.toList()
    }

    /** 纯 CJK 词段的字符二元组：对中英混排拆分后的 CJK 段同样展开，弥补中文无空格分词。 */
    private fun bigramsOf(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val terms = ArrayList<String>()
        for (raw in TERM_SPLIT.split(text)) {
            if (raw.isEmpty()) continue
            for (segment in segmentMixedToken(raw)) {
                val token = segment.lowercase()
                if (token.length < MIN_TERM_LENGTH || token in STOP_WORDS) continue
                if (token.length < CJK_BIGRAM_MIN_LENGTH || !token.all { isCjk(it) }) continue
                for (i in 0 until token.length - 1) {
                    terms += token.substring(i, i + 2)
                }
            }
        }
        return terms
    }

    /**
     * 把单个字母数字串按「连续 CJK / 连续 ASCII / 驼峰边界」切开，同时保留整段 ASCII 以便精确命中。
     *
     * 例：`Git推送` → `["Git", "推送"]`；`Compose列表` → `["Compose", "列表"]`；
     * `MemorySyncManager` → `["MemorySyncManager", "Memory", "Sync", "Manager"]`。
     */
    private fun segmentMixedToken(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val runs = ArrayList<String>(4)
        var start = 0
        var prevCjk = isCjk(raw[0])
        for (i in 1 until raw.length) {
            val curCjk = isCjk(raw[i])
            if (curCjk != prevCjk) {
                runs += raw.substring(start, i)
                start = i
                prevCjk = curCjk
            }
        }
        runs += raw.substring(start)

        val out = ArrayList<String>(runs.size * 2)
        for (run in runs) {
            out += run
            if (!isCjk(run[0])) {
                splitCamelCase(run, out)
            }
        }
        return out
    }

    /** 按驼峰边界（`aB` 或 `ABCd` → `AB` + `Cd`）拆分 ASCII 标识符。 */
    private fun splitCamelCase(token: String, out: MutableList<String>) {
        if (token.length < 3) return
        var start = 0
        for (i in 1 until token.length) {
            val prev = token[i - 1]
            val cur = token[i]
            val next = if (i + 1 < token.length) token[i + 1] else '\u0000'
            val boundary = (cur.isUpperCase() && (prev.isLowerCase() || prev.isDigit())) ||
                (cur.isUpperCase() && prev.isUpperCase() && next.isLowerCase())
            if (boundary) {
                if (i - start >= MIN_TERM_LENGTH) out += token.substring(start, i)
                start = i
            }
        }
        if (start > 0 && token.length - start >= MIN_TERM_LENGTH) {
            out += token.substring(start)
        }
    }

    /**
     * 是否 CJK 汉字（Unicode 基本区）：只有纯汉字的词才需要展开 bigram。
     */
    private fun isCjk(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

    /** 条目切词索引（走 [MemoryFileCache.termIndexOf] 惰性缓存，避免每次检索全库重切正文）。 */
    internal fun termIndexOf(memory: Memory): MemoryFileCache.TermIndex =
        MemoryFileCache.termIndexOf(memory) { mem ->
            val keywordTerms = HashSet<String>()
            mem.keywords.forEach { keywordTerms.addAll(termsOf(it)) }
            val nameTerms = termsOf(mem.name).toHashSet()
            val descriptionTerms = termsOf(mem.description).toHashSet()
            val contentTerms = termsOf(mem.content).toHashSet()
            val metadataTerms = HashSet<String>(keywordTerms.size + nameTerms.size + descriptionTerms.size).apply {
                addAll(keywordTerms)
                addAll(nameTerms)
                addAll(descriptionTerms)
            }
            val allTerms = HashSet<String>(metadataTerms.size + contentTerms.size).apply {
                addAll(metadataTerms)
                addAll(contentTerms)
            }
            MemoryFileCache.TermIndex(
                keywordTerms = keywordTerms,
                nameTerms = nameTerms,
                descriptionTerms = descriptionTerms,
                contentTerms = contentTerms,
                metadataTerms = metadataTerms,
                allTerms = allTerms,
            )
        }

    /** 单个词在条目各字段里拿到的最高字段权重（keywords > name > description > content）。 */
    private fun fieldWeightOf(term: String, termIndex: MemoryFileCache.TermIndex): Double = when {
        term in termIndex.keywordTerms -> SEARCH_KEYWORD_WEIGHT
        term in termIndex.nameTerms -> SEARCH_NAME_WEIGHT
        term in termIndex.descriptionTerms -> SEARCH_DESCRIPTION_WEIGHT
        term in termIndex.contentTerms -> SEARCH_CONTENT_WEIGHT
        else -> 0.0
    }

    /**
     * 长 CJK 词在条目索引里的 bigram 覆盖率。
     *
     * 「记忆同步」对不上条目里的整串「记忆同步的周期设置」，但它的二元组全在；「完全生僻词」
     * 只在撞上「完全」时才中一个。用比例而不是绝对命中数分得开两种情况。非 CJK 词只认整词。
     */
    private fun coverageOf(term: String, indexed: Set<String>): Double {
        if (term.length < CJK_BIGRAM_MIN_LENGTH || !term.all { isCjk(it) }) return 0.0
        var hits = 0
        for (i in 0 until term.length - 1) {
            if (term.substring(i, i + 2) in indexed) hits++
        }
        return hits.toDouble() / (term.length - 1)
    }

    /**
     * `memory` 工具 search 动作的排序。
     *
     * 与注入排序共用同一套 IDF 与时间衰减（打分口径只许一处），但匹配方向相反：注入时拿「任务
     * 文本」去找条目，检索时拿「用户输入」去找条目，所以这里按「query 的词是否出现在条目索引里」计分，
     * 并叠加字段权重（keywords > name > description > content）与全字段 IDF 口径。
     *
     * 入围门槛不是分数，而是「至少有一个原始词命中」：实测 608 条语料里，纯噪音查询（乱码 +
     * 生僻词）的命中全部来自 bigram 碎片，而分数高低跟语料规模挂钩、换个作用域组合就变，拿绝对值
     * 当门槛分不开噪音与单关键词查询（如 `PRoot`）。bigram 一律降为加分项，不再单独决定入围。
     */
    internal fun searchMemories(query: String, candidates: List<Memory>, limit: Int): List<Memory> {
        val raw = rawTermsOf(query).distinct()
        if (raw.isEmpty() || candidates.isEmpty()) return emptyList()
        val rawSet = raw.toHashSet()
        val bigrams = bigramsOf(query).distinct().filterNot { it in rawSet }
        val total = candidates.size
        val frequencies = documentFrequencies(candidates, includeContent = true)
        return candidates.mapNotNull { memory ->
            val termIndex = termIndexOf(memory)
            val indexed = termIndex.allTerms
            val exactHits = raw.filter { it in indexed }
            // 中文词在条目里是一条整串（切词不细分汉字），整串对不上是常态，所以再看 bigram
            // 覆盖率：真讲同一件事的词大部分二元组都在，碎片撞车只会中一两个。
            val qualified = exactHits.isNotEmpty() ||
                raw.any { coverageOf(it, indexed) >= MIN_TERM_COVERAGE }
            if (!qualified) return@mapNotNull null
            val score = exactHits.sumOf { idf(it, total, frequencies) * fieldWeightOf(it, termIndex) } +
                BIGRAM_HIT_DISCOUNT * bigrams.filter { it in indexed }.sumOf {
                    idf(it, total, frequencies) * fieldWeightOf(it, termIndex)
                }
            val weighted = score * recencyFactor(memory)
            if (weighted < MIN_SEARCH_SCORE) null else memory to weighted
        }.sortedWith(
            compareByDescending<Pair<Memory, Double>> { it.second }
                .thenByDescending { it.first.file?.lastModified() ?: 0L }
                .thenBy { it.first.name.lowercase() }
        ).take(limit).map { it.first }
    }

    private companion object {
        /** 近重复提示的最低相关度：至少命中一个关键词或名称才值得提醒，避免提示噪声。 */
        const val SIMILAR_MEMORY_MIN_SCORE = 2.0

        /**
         * 判定「换了话题」的重叠系数下限。低于它就认为当前提问与建立清单时不是同一件事，
         * 失效重排注入清单。取 0.25 偏保守：宁可慢一拍让位，也别把同一话题内的提示词反复重排。
         */
        const val TOPIC_DRIFT_THRESHOLD = 0.25

        /** 注入清单的条数上限。超出的条目只是不进提示词，文件仍在，模型仍可 read / edit / delete。 */
        const val MAX_INJECTED_MEMORIES = 60

        /** 自动降级标记落在用量存储的这个作用域下，与真实使用记录分开。 */
        private const val DEMOTED_SCOPE = "auto-demoted"

        /** 遗忘阈值（天）：超过这么久没改动的普通条目不再注入。 */
        const val STALE_MEMORY_DAYS = 180L

        const val STALE_MEMORY_MILLIS = STALE_MEMORY_DAYS * 24L * 60L * 60L * 1000L

        /** 关键词 / 名称 / 描述命中一次的权重：keywords 最准，description 最噪。 */
        const val KEYWORD_HIT_WEIGHT = 3
        const val NAME_HIT_WEIGHT = 2
        const val DESCRIPTION_HIT_WEIGHT = 1

        /** 检索各字段命中权重：keywords > name > description > content，避免正文弱匹配压过精确元信息。 */
        const val SEARCH_KEYWORD_WEIGHT = 3.0
        const val SEARCH_NAME_WEIGHT = 2.0
        const val SEARCH_DESCRIPTION_WEIGHT = 1.5
        const val SEARCH_CONTENT_WEIGHT = 1.0

        /** description 命中数封顶，防止长篇描述凭字数压过 keywords。 */
        const val MAX_DESCRIPTION_HITS = 4

        /** 参与命中的最短词长：单字噪音太大，不值得计入。 */
        const val MIN_TERM_LENGTH = 2

        /** bigram 命中只算加分，权重减半：碎片撞上的概率太高，不该与整词命中同权。 */
        const val BIGRAM_HIT_DISCOUNT = 0.5

        /** 长 CJK 词算「命中」所需的最小 bigram 覆盖率：一半以上，碎片撞车通常只中一两个。 */
        const val MIN_TERM_COVERAGE = 0.5

        /** 检索分数的下限（已含时间衰减）：只挡「超常见词 × 极旧条目」的组合，噪音靠原始词命中拦。 */
        const val MIN_SEARCH_SCORE = 1.0

        /** CJK 词至少这么长才展开 bigram（两字词本身就是它的大二元组，无需重复展开）。 */
        const val CJK_BIGRAM_MIN_LENGTH = 3

        /** 纯 CJK 长串触发虚词辅助切分的最短长度。 */
        const val CJK_PHRASE_SPLIT_MIN_LENGTH = 4

        /** 正文前段参与相似性特征抽取的最大字符数。 */
        const val SIMILAR_CONTENT_SNIPPET_CHARS = 400

        /** 正文中提取并混入相似度查询的高信号词上限，防止长文刷分。 */
        const val MAX_CONTENT_QUERY_TERMS = 12

        /** 按「非字母数字」切词：CJK 汉字属 \p{L}，会与相邻汉字连成一整串。 */
        val TERM_SPLIT = Regex("[^\\p{L}\\p{N}]+")

        /** 中文长串常见功能虚词与疑问连接词：仅用于切出前后的实词片段。 */
        val CJK_FUNCTION_SPLIT = Regex("(?:怎么|如何|为什么|何时|如果|的|了|在|是|把|被|给|对|与|和|或|及|当)+")

        /** 常见虚词 / 停用词：命中它们不说明相关，直接不计。 */
        val STOP_WORDS = setOf(
            "the", "and", "for", "with", "from", "this", "that", "is", "are", "was", "were",
            "一个", "这个", "那个", "就是", "可以", "已经", "还有", "如果", "所以", "但是", "因为",
            "全部", "需要", "注意", "表示", "使用", "进行", "没有", "不是", "以及", "或者"
        )
    }

    /**
     * 找「可能意同的已有条目」，供 memory 工具在保存后提醒模型改用 edit。
     *
     * 复用与注入排序同一套相关度打分（keywords > name > description），只比元信息不比正文：
     * 正文比对要么靠分词要么靠向量，成本与误报都不划算，宁可漏报也不误报。
     * 同名条目已被排除——那是覆盖，不是重名。
     */
    fun findSimilarMemories(
        name: String,
        description: String,
        projectRoot: String?,
        limit: Int = 3,
        scope: MemoryScope? = null,
        content: String = ""
    ): List<Memory> {
        val query = buildSimilarQuery(name, description, content)
        val candidates = listMemories(projectRoot, scope)
            .filterNot { it.name.equals(name, ignoreCase = true) }
            // 摘要（digest）只留档、不进注入：被相似度选中就会引导调用方把新知识 edit 进这条
            // 看不见的条目里，写进去等于写进黑洞。
            .filterNot { it.type == MemoryType.DIGEST }
        val frequencies = documentFrequencies(candidates)
        return candidates
            .asSequence()
            .map { it to relevanceScore(it, query, candidates.size, frequencies) }
            .filter { it.second >= SIMILAR_MEMORY_MIN_SCORE }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .toList()
    }

    /** 构造相似度检索串：传入正文时提取前段实体词与高频关键词并入查询，避免换个标题就漏检同义条目。 */
    private fun buildSimilarQuery(name: String, description: String, content: String): String {
        val base = "$name $description".lowercase()
        if (content.isBlank()) return base
        val snippet = content.take(SIMILAR_CONTENT_SNIPPET_CHARS)
        val entities = MemoryEntities.extract(snippet)
        val counts = LinkedHashMap<String, Int>()
        for (term in rawTermsOf(snippet)) {
            if (term.length >= MIN_TERM_LENGTH && term !in base) {
                counts[term] = (counts[term] ?: 0) + 1
            }
        }
        val topTerms = counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length })
            .take(MAX_CONTENT_QUERY_TERMS)
            .map { it.key }
        val extra = (entities + topTerms).distinct()
        return if (extra.isEmpty()) base else "$base ${extra.joinToString(" ")}"
    }

    /** 读取指定 memory 的完整指令正文；不存在 / 解析失败返回 null。 */
    fun loadContent(name: String, projectRoot: String?, scope: MemoryScope? = null): String? =
        findMemory(name, projectRoot, scope)?.content

    fun saveMemory(name: String, description: String, content: String, scope: MemoryScope, projectRoot: String?, type: MemoryType? = null, expiresAt: Long? = null, pending: Boolean? = null, keywords: List<String>? = null): Boolean {
        if (type == MemoryType.DIGEST) return false
        // SOUL.md 的 frontmatter 是人格自己的 schema，记忆格式写过去会抹掉头像与风格。
        if (isSoulFile(name)) return false
        val existing = existingMemoryOf(name, scope, projectRoot)
        // 未显式指定的字段沿用原值：否则覆盖 / 合并一条 identity 记忆会抹掉它的 type，
        // 重写一条短期记忆也会把它变成永久（反过来同理）；「待确认」标记同理，
        // 只有调用方明确表态（比如用户在设置页保存）才清除。
        val effectiveType = type ?: existing?.type
        val effectiveExpiresAt = expiresAt ?: existing?.expiresAt
        val effectivePending = pending ?: existing?.pending ?: false
        val effectiveKeywords = keywords ?: existing?.keywords
        return when (scope) {
            MemoryScope.GLOBAL ->
                globalMemorySource.saveMemory(name, description, content, effectiveType, effectiveExpiresAt, effectivePending, effectiveKeywords)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) false
                else projectSource(projectRoot).saveMemory(name, description, content, effectiveType, effectiveExpiresAt, effectivePending, effectiveKeywords)
            }
        }
    }

    /**
     * 带乐观锁的保存（新建或覆盖）。与 [saveMemory] 的唯一区别是：把版本冲突与写盘失败分开回报。
     *
     * 沿用与 [saveMemory] 同一套字段继承规则（未显式指定的 type / expiresAt / pending / keywords
     * 取原值），否则带版本校验的覆盖会抹掉 identity 分类或短期记忆的过期时间。
     */
    fun writeMemory(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        projectRoot: String?,
        type: MemoryType? = null,
        expiresAt: Long? = null,
        pending: Boolean? = null,
        keywords: List<String>? = null,
        expectedVersion: String? = null
    ): MemoryWriteResult {
        if (type == MemoryType.DIGEST) return MemoryWriteResult.Failure("DIGEST_PROTECTED", "DIGEST_PROTECTED")
        // 人格文件必须走 SoulStore 或直接写文件，不能拿记忆条目的格式覆盖。
        if (isSoulFile(name)) return MemoryWriteResult.Failure(
            "PROTECTED_FILE",
            "SOUL.md 是人格文件，frontmatter 用 icon/style/lang；用记忆格式写会抹掉头像与风格。改人格请直接写文件或在设置里改"
        )
        val existing = existingMemoryOf(name, scope, projectRoot)
        val effectiveType = type ?: existing?.type
        val effectiveExpiresAt = expiresAt ?: existing?.expiresAt
        val effectivePending = pending ?: existing?.pending ?: false
        val effectiveKeywords = keywords ?: existing?.keywords
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.writeMemory(
                name, description, content, effectiveType, effectiveExpiresAt, effectivePending,
                effectiveKeywords, expectedVersion
            )
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) {
                    MemoryWriteResult.Failure("NO_WORKSPACE", "当前未选择工作区，无法保存项目级记忆")
                } else {
                    projectSource(projectRoot).writeMemory(
                        name, description, content, effectiveType, effectiveExpiresAt, effectivePending,
                        effectiveKeywords, expectedVersion
                    )
                }
            }
        }
    }

    private fun sourceFor(scope: MemoryScope, projectRoot: String?): MemorySource? = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource
        MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }?.let(::projectSource)
    }

    internal fun createDigest(
        name: String, description: String, content: String, scope: MemoryScope, projectRoot: String?
    ): MemoryWriteResult {
        val root = sourceFor(scope, projectRoot)?.root ?: return MemoryWriteResult.Failure("NO_WORKSPACE", "NO_WORKSPACE")
        return MemoryFileStorage.saveChecked(
            root, scope, name, description, content, MemoryType.DIGEST, null, false, null,
            MemorySource.VERSION_NEW, internalDigest = true
        )
    }

    internal fun rewriteSnapshot(
        memory: Memory, projectRoot: String?, description: String = memory.description,
        content: String = memory.content, type: MemoryType = memory.type
    ): Boolean = synchronized(MemoryFileStorage.lock) {
        if (memory.pending || memory.version.isBlank() || memory.file == null) return false
        val source = sourceFor(memory.scope, projectRoot) ?: return false
        if (memory.file.parentFile != source.root) return false
        source.writeMemory(
            memory.name, description, content, type, memory.expiresAt, memory.pending,
            memory.keywords, expectedVersion = memory.version
        ) == MemoryWriteResult.Success
    }

    internal fun forgetSnapshot(memory: Memory, projectRoot: String?): Boolean = synchronized(MemoryFileStorage.lock) {
        val source = sourceFor(memory.scope, projectRoot) ?: return false
        val file = memory.file ?: return false
        if (memory.type != MemoryType.EVENT || memory.pending || memory.version.isBlank() || file.parentFile != source.root) return false
        val current = MemoryParser.parse(file, memory.scope) ?: return false
        if (current.version != memory.version || current.name != memory.name) return false
        // 归档可能复用既有快照；删除本体失败时不能把历史一起删掉。
        MemorySource.archiveFile(file.parentFile!!, file, memory.name, memory.version) ?: return false
        if (!file.delete()) return false
        MemoryFileCache.invalidate(file)
        true
    }

    private val transientReads = java.util.concurrent.ConcurrentHashMap<java.io.File, Long>()

    internal fun recordUsage(memory: Memory, persist: Boolean) {
        memory.file?.let { transientReads[it] = System.currentTimeMillis() }
        runCatching {
            if (persist) memoryUsageStore.record(memory.usageScopeKey(), memory.name)
            else memoryUsageStore.touch(listOf(memory.usageScopeKey() to memory.name))
        }
    }

    internal fun recordInlineUsage(keys: List<Pair<String, String>>) {
        if (keys.isNotEmpty()) runCatching { memoryUsageStore.touch(keys, inline = true) }
    }

    internal fun recordDemotedRead(memory: Memory, projectRoot: String?) {
        if (!memory.description.endsWith(DEMOTED_DESCRIPTION_LABEL)) return
        val key = demotedKey(memory, projectRoot) ?: return
        runCatching { memoryUsageStore.record(DEMOTED_SCOPE, key) }
    }

    internal fun lastTransientRead(memory: Memory): Long = memory.file?.let { transientReads[it] } ?: 0L

    internal fun promoteIfDemoted(memory: Memory, projectRoot: String?): Memory = runCatching {
        val name = memory.name
        if (memory.type != MemoryType.WORKFLOW || memory.pending ||
            !memory.description.endsWith(DEMOTED_DESCRIPTION_LABEL)
        ) return@runCatching memory
        synchronized(MemoryFileStorage.lock) {
            val key = demotedKey(memory, projectRoot) ?: return@runCatching memory
            val marked = memoryUsageStore.useCount(DEMOTED_SCOPE, key) > 0 ||
                (memory.scope == MemoryScope.GLOBAL && memoryUsageStore.useCount(DEMOTED_SCOPE, name) > 0)
            if (!marked) return@runCatching memory
            val saved = rewriteSnapshot(
                memory, projectRoot, description = memory.description.removeSuffix(DEMOTED_DESCRIPTION_LABEL).trim(),
                type = MemoryType.IDENTITY
            )
            if (!saved) return@runCatching memory
            memoryUsageStore.clear(DEMOTED_SCOPE, key)
            if (memory.scope == MemoryScope.GLOBAL) memoryUsageStore.clear(DEMOTED_SCOPE, name)
            FileLogger.i("MemoryRepository", "恢复常驻：$name（降级后被取用过）")
            findMemory(name, projectRoot, memory.scope) ?: memory
        }
    }.getOrDefault(memory)

    internal fun demoteSnapshot(memory: Memory, projectRoot: String?): Boolean = synchronized(MemoryFileStorage.lock) {
        if (memory.type != MemoryType.IDENTITY) return false
        val description = memory.description.removeSuffix(DEMOTED_DESCRIPTION_LABEL) + DEMOTED_DESCRIPTION_LABEL
        if (!rewriteSnapshot(memory, projectRoot, description = description, type = MemoryType.WORKFLOW)) return false
        true
    }

    private fun demotedKey(memory: Memory, projectRoot: String?): String? {
        if (memory.scope == MemoryScope.GLOBAL) return "GLOBAL:${memory.name}"
        val source = sourceFor(memory.scope, projectRoot) ?: return null
        val dir = memory.file?.parentFile ?: source.root ?: return null
        // 与普通读取统计共用实际记忆目录，避免项目级自动降级标记跨工作区串用。
        return "${memory.copy(file = dir).usageScopeKey()}:${memory.name}"
    }

    /** 已存在条目的分类；不存在时返回 null（新建交给 MemoryParser 的启发式推断）。 */
    private fun existingMemoryOf(name: String, scope: MemoryScope, projectRoot: String?): Memory? =
        findMemory(name, projectRoot, scope)

    fun editMemory(
        name: String,
        edits: List<MemoryEdit>,
        scope: MemoryScope,
        projectRoot: String?,
        expectedVersion: String? = null
    ): MemoryEditResult {
        // 人格文件的 frontmatter 是 name/icon/style/lang 另一套 schema，用记忆格式写回会
        // 把头像与风格抹成 description/type。save/write/delete 早就拦了，这里一直是通的。
        if (isSoulFile(name)) {
            return MemoryEditResult.Error("SOUL_PROTECTED", "人格文件不能用记忆格式编辑，请到设置的人格分区修改")
        }
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.editMemory(name, edits, expectedVersion)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) MemoryEditResult.Error("NO_WORKSPACE", "当前未选择工作区，无法编辑项目级记忆")
                else projectSource(projectRoot).editMemory(name, edits, expectedVersion)
            }
        }
    }

    fun deleteMemory(name: String, scope: MemoryScope, projectRoot: String?): Boolean {
        if (isSoulFile(name)) return false
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.deleteMemory(name)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) false
                else projectSource(projectRoot).deleteMemory(name)
            }
        }
    }

    /**
     * 把一条没能写成本体的内容存进归档目录。
     *
     * 归档只落在对应作用域的记忆根目录下（全局或该项目），不跨作用域写入——项目记忆里
     * 的候选不该因为同名条目在全局就跑到全局目录去。
     */
    fun archiveContent(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        projectRoot: String?,
        type: MemoryType? = null,
        keywords: List<String> = emptyList(),
        expiresAt: Long? = null,
        pending: Boolean = false,
        avoid: Boolean = false
    ): Boolean {
        return when (scope) {
            MemoryScope.GLOBAL -> globalMemorySource.archiveContent(name, description, content, type, keywords, expiresAt, pending, avoid)
            MemoryScope.PROJECT -> {
                if (projectRoot.isNullOrBlank()) false
                else projectSource(projectRoot).archiveContent(name, description, content, type, keywords, expiresAt, pending, avoid)
            }
        }
    }

    /** 列归档：设置页「归档」视图用。 */
    /** 清理归档（archive/）：全局与项目各清各的，返回删除文件数。 */
    fun pruneArchive(scope: MemoryScope, projectRoot: String?, keepDays: Int = 30, keepFiles: Int = 300): Int = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource.pruneArchive(keepDays, keepFiles)
        MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }
            ?.let { projectSource(it).pruneArchive(keepDays, keepFiles) } ?: 0
    }

    fun listArchive(scope: MemoryScope, projectRoot: String?): List<MemoryArchiveInfo> = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource.listArchive()
        MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }
            ?.let { projectSource(it).listArchive() } ?: emptyList()
    }

    fun readArchive(fileName: String, scope: MemoryScope, projectRoot: String?): String? = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource.readArchive(fileName)
        MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }
            ?.let { projectSource(it).readArchive(fileName) }
    }

    /** 恢复一条归档为正式记忆；同名现有条目会先被归档（见 [MemorySource.restoreArchive]）。 */
    fun restoreArchive(fileName: String, scope: MemoryScope, projectRoot: String?): Boolean = when (scope) {
        MemoryScope.GLOBAL -> globalMemorySource.restoreArchive(fileName)
        MemoryScope.PROJECT -> projectRoot?.takeIf { it.isNotBlank() }
            ?.let { projectSource(it).restoreArchive(fileName) } ?: false
    }

    /**
     * 回滚一条记忆到最近一次归档快照（覆盖写之前会自动留档，所以不需要额外备份）。
     *
     * 按「同名 + 时间最新」取，调用方不用知道归档文件名。恢复成功返回被用的归档文件名；
     * 没有可用的归档时返回 null。
     */
    fun restoreLatestArchive(name: String, scope: MemoryScope, projectRoot: String?): String? {
        // 归档名格式是「<名字>-<yyyyMMdd-HHmmss>[-<序号>].md」；用 startsWith 比前缀会让
        // `foo` 命中 `foo-bar-20260101-000000.md`，把别的条目回滚成 foo。要求整名严格匹配。
        val pattern = Regex(
            "^" + Regex.escape(MemorySource.sanitizeName(name)) + "-\\d{8}-\\d{6}(-\\d+)?\\.md$",
            RegexOption.IGNORE_CASE
        )
        val latest = listArchive(scope, projectRoot)
            .filter { pattern.matches(it.fileName) }
            .maxByOrNull { it.modifiedAt }
            ?: return null
        return if (restoreArchive(latest.fileName, scope, projectRoot)) latest.fileName else null
    }
}

/**
 * 时间衰减系数：近期改动过的条目更可能仍然有效，命中强度按年龄打折。
 *
 * 取不到文件或 mtime（内存构造、远端同步中）时返回 1.0——缺时间信息不该变成降权理由。
 * 提成顶层纯函数是为了让检索与注入排序共用一套口径，两边各写一套阈值必然随时间漂移。
 *
 * 刻意只看 mtime、不像 [MemoryRepository.staleDeadline] 那样把 lastUsedAt 也算进来：两者回答的
 * 不是同一个问题——这里问「内容新不新」（读得多但没改过的旧知识依然是旧的），那里问「要不要
 * 遗忘」（被反复取用说明仍有价值）。把两套口径合并会让「经常 read 的老条目」在排序上被人为加热。
 */
internal fun recencyFactor(memory: Memory): Double {
    val lastModified = memory.file?.lastModified() ?: return RECENCY_FACTOR_FRESH
    if (lastModified <= 0L) return RECENCY_FACTOR_FRESH
    val age = System.currentTimeMillis() - lastModified
    if (age < 0L) return RECENCY_FACTOR_FRESH
    return when {
        age <= RECENCY_FRESH_MILLIS -> RECENCY_FACTOR_FRESH
        age <= RECENCY_MONTH_MILLIS -> RECENCY_FACTOR_MONTH
        age <= RECENCY_QUARTER_MILLIS -> RECENCY_FACTOR_QUARTER
        else -> RECENCY_FACTOR_OLD
    }
}

private const val DAY_MILLIS = 24L * 60L * 60L * 1_000L

/** 一周内改动过：仍按满权重计。 */
private const val RECENCY_FRESH_MILLIS = 7L * DAY_MILLIS

/** 一个月内改动过。 */
private const val RECENCY_MONTH_MILLIS = 30L * DAY_MILLIS

/** 一个季度内改动过。 */
private const val RECENCY_QUARTER_MILLIS = 90L * DAY_MILLIS

private const val RECENCY_FACTOR_FRESH = 1.0
private const val RECENCY_FACTOR_MONTH = 0.85
private const val RECENCY_FACTOR_QUARTER = 0.7
private const val RECENCY_FACTOR_OLD = 0.5
