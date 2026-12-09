package com.aharou.feature.voice.correction

import android.content.Context
import com.aharou.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 纠错用的本地小词典，只吃 App 自己攒的数据：
 *  - 用户改过的识别文本（[learnFromEdit]）与被采纳的纠错（[learnFromAccepted]）→ 听错对；
 *  - 用户自己打过的词（[recordUserText]）→ 常用词，用来告诉模型「这些写法是对的」。
 *
 * 不读任何别的 App 的数据，也不上传：全部落在私有目录的 `voice-correction/dictionary.jsonl`，
 * 一行一条，坏行跳过不影响其余条目（文件被写坏时最多丢一条，不是整份）。
 */
@Singleton
class VoiceCorrectionDictionary @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    @Serializable
    private data class Line(
        /** `pair` 听错对 / `term` 常用词。 */
        val t: String,
        val f: String? = null,
        val o: String? = null,
        val w: String? = null,
        val n: Int = 0,
        val at: Long = 0,
    )

    private class PairStat(val from: String, val to: String, var count: Int, var lastAt: Long)

    private class TermStat(val word: String, var count: Int, var lastAt: Long)

    private val lock = Mutex()
    private var loaded = false
    private val pairs = LinkedHashMap<String, PairStat>()
    private val terms = LinkedHashMap<String, TermStat>()

    /**
     * 用一次真实修改喂词典。返回被记录的替换对（空表示这次修改没有可学的信息）。
     * 整句重写不算「听错」，改动比例超过 [MAX_LEARN_RATIO] 直接丢。
     */
    suspend fun learnFromEdit(before: String, after: String): List<CorrectionPair> {
        if (before == after) return emptyList()
        val trimmedBefore = before.trim()
        val trimmedAfter = after.trim()
        if (trimmedBefore.isEmpty() || trimmedAfter.isEmpty()) return emptyList()
        if (VoiceCorrectionDiff.changeRatio(trimmedBefore, trimmedAfter) > MAX_LEARN_RATIO) return emptyList()
        val learned = VoiceCorrectionDiff.pairs(trimmedBefore, trimmedAfter).filter(::isLearnable)
        if (learned.isEmpty()) return emptyList()
        mutate { applyPairs(learned) }
        return learned
    }

    /** 用户采纳了模型给的纠错：这一对可信，记进去。 */
    suspend fun learnFromAccepted(outcome: CorrectionOutcome) {
        if (!outcome.hasChange) return
        val learnable = outcome.pairs.filter(::isLearnable)
        if (learnable.isEmpty()) return
        mutate { applyPairs(learnable) }
    }

    /** 记下用户自己打的字，攒常用词。只挑稳定出现过的（[MIN_TERM_COUNT] 次起才算）。 */
    suspend fun recordUserText(text: String) {
        if (text.isBlank()) return
        val mined = mineTerms(text)
        if (mined.isEmpty()) return
        mutate {
            val now = System.currentTimeMillis()
            for (word in mined) {
                val existing = terms[word]
                if (existing == null) {
                    terms[word] = TermStat(word, 1, now)
                } else {
                    existing.count += 1
                    existing.lastAt = now
                }
            }
        }
    }

    /**
     * 给这段识别文本找本地证据：听错对按「原样出现」与「差一个字」两档置信度，
     * 常用词只作为「别改它」的保护项。
     */
    suspend fun candidates(transcript: String, limit: Int = MAX_CANDIDATES): List<CorrectionCandidate> {
        if (transcript.isBlank()) return emptyList()
        // 取快照再扫描：读写不共用同一时刻的集合，避免边写边读时抛并发修改。
        val (pairSnapshot, termSnapshot) = lock.withLock {
            ensureLoadedLocked()
            pairs.values.map { Triple(it.from, it.to, it.count) } to terms.values.map { it.word to it.count }
        }
        val hits = ArrayList<CorrectionCandidate>()
        for ((from, to, _) in pairSnapshot) {
            if (!from.isMeaningful()) continue
            if (transcript.contains(from)) {
                hits.add(CorrectionCandidate(from, to, 0.9))
            } else if (from.length >= 3 && hasNearWindow(transcript, from)) {
                // 两字词「差一个字」就是一半不同，太宽，只给三字以上的词开这条路。
                hits.add(CorrectionCandidate(from, to, 0.55))
            }
        }
        for ((word, count) in termSnapshot) {
            if (count < MIN_TERM_COUNT || !word.isMeaningful()) continue
            if (transcript.contains(word)) {
                hits.add(CorrectionCandidate(word, word, 0.6, protected = true))
            } else if (word.length >= 3 && hasNearWindow(transcript, word)) {
                hits.add(CorrectionCandidate(word, word, 0.35, protected = true))
            }
        }
        return hits.sortedByDescending { it.confidence }.take(limit)
    }

    /** 清空全部本地学习数据（留给设置页的「清除收集数据」）。 */
    suspend fun clear() {
        lock.withLock {
            loaded = true
            pairs.clear()
            terms.clear()
        }
        withContext(Dispatchers.IO) { runCatching { storeFile().delete() } }
    }

    // ---- 内部 ----

    private suspend fun mutate(update: () -> Unit) {
        lock.withLock {
            ensureLoadedLocked()
            update()
            persistLocked()
        }
    }

    private fun applyPairs(list: List<CorrectionPair>) {
        val now = System.currentTimeMillis()
        for (pair in list) {
            val key = "${pair.from}|${pair.to}"
            val existing = pairs[key]
            if (existing == null) {
                pairs[key] = PairStat(pair.from, pair.to, 1, now)
            } else {
                existing.count += 1
                existing.lastAt = now
            }
        }
    }

    private fun isLearnable(pair: CorrectionPair): Boolean =
        pair.from.length in 1..MAX_PAIR_CHARS &&
            pair.to.length in 1..MAX_PAIR_CHARS &&
            pair.from != pair.to &&
            pair.from.isNotBlank() &&
            pair.to.isNotBlank()

    private fun hasNearWindow(text: String, word: String): Boolean {
        val size = word.length
        if (size == 0 || size > text.length) return false
        var start = 0
        while (start + size <= text.length) {
            if (differsByOne(text, start, word)) return true
            start++
        }
        return false
    }

    private fun differsByOne(text: String, start: Int, word: String): Boolean {
        var diff = 0
        for (k in word.indices) {
            if (text[start + k] != word[k]) {
                diff++
                if (diff > 1) return false
            }
        }
        return diff == 1
    }

    private fun mineTerms(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (match in ASCII_WORD.findAll(text)) {
            val word = match.value
            if (word.length >= 2 && word.lowercase() !in ASCII_STOPWORDS) out.add(word)
        }
        // 没有分词器，中文只取较短的连写片段当候选；出现次数不够的不会进候选。
        for (match in CJK_RUN.findAll(text)) {
            val run = match.value
            if (run.length in 2..MAX_CJK_TERM && run !in CJK_STOPWORDS) out.add(run)
        }
        return out.toList()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val file = storeFile()
        if (!file.exists()) return
        val lines = runCatching { file.readLines() }.getOrElse {
            FileLogger.w(TAG, "纠错词典读取失败，按空词典处理", it)
            return
        }
        for (line in lines) {
            if (line.isBlank()) continue
            val parsed = runCatching { JSON.decodeFromString(Line.serializer(), line) }.getOrNull() ?: continue
            when (parsed.t) {
                "pair" -> {
                    val from = parsed.f ?: continue
                    val to = parsed.o ?: continue
                    val stat = pairs["$from|$to"] ?: PairStat(from, to, 0, 0).also { pairs["$from|$to"] = it }
                    stat.count += parsed.n
                    stat.lastAt = maxOf(stat.lastAt, parsed.at)
                }
                "term" -> {
                    val word = parsed.w ?: continue
                    val stat = terms[word] ?: TermStat(word, 0, 0).also { terms[word] = it }
                    stat.count += parsed.n
                    stat.lastAt = maxOf(stat.lastAt, parsed.at)
                }
            }
        }
    }

    private fun persistLocked() {
        trimLocked()
        runCatching {
            val folder = dir()
            folder.mkdirs()
            val sb = StringBuilder()
            for (stat in pairs.values) {
                sb.append(JSON.encodeToString(Line.serializer(), Line("pair", f = stat.from, o = stat.to, n = stat.count, at = stat.lastAt)))
                sb.append('\n')
            }
            for (stat in terms.values) {
                sb.append(JSON.encodeToString(Line.serializer(), Line("term", w = stat.word, n = stat.count, at = stat.lastAt)))
                sb.append('\n')
            }
            val tmp = File(folder, "$STORE_NAME.tmp")
            tmp.writeText(sb.toString())
            Files.move(
                tmp.toPath(),
                storeFile().toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }.onFailure { FileLogger.w(TAG, "纠错词典写入失败（不影响语音输入）", it) }
    }

    private fun trimLocked() {
        if (pairs.size > MAX_PAIRS) {
            val keep = pairs.entries.sortedByDescending { it.value.count }.take(MAX_PAIRS).map { it.key }.toSet()
            pairs.keys.retainAll(keep)
        }
        if (terms.size > MAX_TERMS) {
            val keep = terms.entries.sortedByDescending { it.value.count }.take(MAX_TERMS).map { it.key }.toSet()
            terms.keys.retainAll(keep)
        }
    }

    private fun dir(): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun storeFile(): File = File(dir(), STORE_NAME)

    private companion object {
        const val TAG = "VoiceCorrectionDict"
        const val DIR_NAME = "voice-correction"
        const val STORE_NAME = "dictionary.jsonl"
        const val MAX_PAIRS = 400
        const val MAX_TERMS = 600
        const val MAX_PAIR_CHARS = 24
        const val MAX_CANDIDATES = 20
        const val MIN_TERM_COUNT = 2
        const val MAX_CJK_TERM = 4

        /** 改动过半说明用户是在重写，不是在纠错。 */
        const val MAX_LEARN_RATIO = 0.5

        val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        val ASCII_WORD = Regex("[A-Za-z][A-Za-z0-9_+.\\-]{1,30}")
        val CJK_RUN = Regex("[\\u4e00-\\u9fff]{2,8}")

        val ASCII_STOPWORDS = setOf(
            "the", "and", "for", "with", "this", "that", "you", "are", "was", "have",
            "not", "but", "can", "will", "from", "they", "what", "when", "how", "all",
            "app", "api",
        )

        val CJK_STOPWORDS = setOf(
            "我们", "你们", "他们", "这个", "那个", "什么", "怎么", "然后", "就是", "可以",
            "一个", "不是", "没有", "现在", "还是", "因为", "所以", "但是", "如果", "这样",
        )

        fun String.isMeaningful(): Boolean = length >= 2 && any { it.isLetterOrDigit() }
    }
}
