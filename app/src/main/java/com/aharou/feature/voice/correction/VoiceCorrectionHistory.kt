package com.aharou.feature.voice.correction

import android.content.Context
import com.aharou.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 一条纠错审查记录：原文、结果、逐对 diff、为什么没改。 */
@Serializable
data class CorrectionRecord(
    val id: String,
    val at: Long,
    val original: String,
    val corrected: String,
    val changed: Boolean,
    /** 拒绝原因；null 表示做过改动或模型认为无需改动。 */
    val reason: String? = null,
    val pairs: List<PairRecord> = emptyList(),
    val summary: String = "",
    val model: String = "",
    val durationMs: Long = 0,
    /** 触发来源（`voice_input` / `edit_learning` / 调用方自定），便于区分是谁发起的。 */
    val source: String = "",
    val failureDetail: String? = null,
) {
    @Serializable
    data class PairRecord(val from: String, val to: String)

    companion object {
        fun of(outcome: CorrectionOutcome, source: String): CorrectionRecord = CorrectionRecord(
            id = UUID.randomUUID().toString(),
            at = System.currentTimeMillis(),
            original = outcome.original,
            corrected = outcome.corrected,
            changed = outcome.hasChange,
            reason = outcome.rejectedReason,
            pairs = outcome.pairs.map { PairRecord(it.from, it.to) },
            summary = outcome.summary,
            model = outcome.modelLabel,
            durationMs = outcome.durationMs,
            source = source,
            failureDetail = outcome.failureDetail,
        )
    }
}

/**
 * 纠错审查历史：每次纠错（含被拒的）追加一行 JSONL，保留最近 [MAX_RECORDS] 条。
 *
 * 存在的意义是「原文不能丢」：模型改了什么、为什么拒绝，事后都能翻出来对。
 * 写失败只记一条日志，绝不影响语音输入——历史是旁证，不是主流程。
 */
@Singleton
class VoiceCorrectionHistory @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val lock = Mutex()
    private var lineCount = -1

    suspend fun append(record: CorrectionRecord): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                val folder = dir().apply { mkdirs() }
                val line = JSON.encodeToString(CorrectionRecord.serializer(), record) + "\n"
                File(folder, STORE_NAME).appendText(line)
                if (lineCount < 0) lineCount = countLines()
                lineCount += 1
                if (lineCount > COMPACT_THRESHOLD) compact()
                true
            }.getOrElse {
                FileLogger.w(TAG, "纠错历史写入失败（不影响语音输入）", it)
                false
            }
        }
    }

    /** 新的在前。坏行跳过，不因为一行损坏丢掉整份历史。 */
    suspend fun recent(limit: Int = MAX_RECORDS): List<CorrectionRecord> = withContext(Dispatchers.IO) {
        val file = storeFile()
        if (!file.exists()) return@withContext emptyList()
        val lines = runCatching { file.readLines() }.getOrElse {
            FileLogger.w(TAG, "纠错历史读取失败", it)
            return@withContext emptyList()
        }
        lines.asReversed().asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching { JSON.decodeFromString(CorrectionRecord.serializer(), line) }.getOrNull()
            }
            .take(limit)
            .toList()
    }

    suspend fun clear() {
        withContext(Dispatchers.IO) {
            lock.withLock {
                runCatching { storeFile().delete() }
                lineCount = 0
            }
        }
    }

    private fun compact() {
        val kept = storeFile().readLines().filter { it.isNotBlank() }.takeLast(MAX_RECORDS)
        val tmp = File(dir(), "$STORE_NAME.tmp")
        tmp.writeText(kept.joinToString("\n", postfix = "\n"))
        Files.move(
            tmp.toPath(),
            storeFile().toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        lineCount = kept.size
    }

    private fun countLines(): Int = runCatching {
        storeFile().bufferedReader().useLines { lines -> lines.count { it.isNotBlank() } }
    }.getOrDefault(0)

    private fun dir(): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun storeFile(): File = File(dir(), STORE_NAME)

    private companion object {
        const val TAG = "VoiceCorrectionHistory"
        const val DIR_NAME = "voice-correction"
        const val STORE_NAME = "history.jsonl"
        const val MAX_RECORDS = 200

        /** 超过上限再多留一段才整理，免得每写一条都重写整份文件。 */
        const val COMPACT_THRESHOLD = MAX_RECORDS + 60

        val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }
    }
}
