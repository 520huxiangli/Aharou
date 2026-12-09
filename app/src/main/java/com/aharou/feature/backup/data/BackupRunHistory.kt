package com.aharou.feature.backup.data

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.feature.backup.domain.remote.BackupTarget
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 这次运行是备份还是恢复。 */
@Serializable
enum class BackupRunKind { BACKUP, RESTORE }

/**
 * 一次运行的总体结果。
 *
 * [PARTIAL] 是这里最要紧的状态：包做出来了、S3 也传上去了，但 WebDAV 没通。
 * 以前这种情况只闪一行红字，事后无从查证「昨晚到底有没有落到 NAS」。
 */
@Serializable
enum class BackupRunStatus { SUCCESS, PARTIAL, FAILED }

/** 单个目标的投递结果，与总体状态分开记。 */
@Serializable
data class BackupTargetOutcome(
    val targetId: String = "",
    val targetName: String = "",
    /** 目标类型（WEBDAV / S3），方便日后目标被删了还能看出当时投去了哪类存储。 */
    val targetType: String = "",
    val succeeded: Boolean,
    /** 上传/下载到的远端文件名，便于人工核对。 */
    val remoteName: String? = null,
    /** 失败摘要（已脱敏、已截断）。 */
    val error: String? = null,
)

/** 一次备份/恢复的运行记录。 */
@Serializable
data class BackupRunRecord(
    val id: String,
    val kind: BackupRunKind,
    val startedAt: Long,
    val finishedAt: Long,
    val status: BackupRunStatus,
    val targets: List<BackupTargetOutcome> = emptyList(),
    val errorSummary: String? = null,
    val sizeBytes: Long = 0,
) {
    val durationMs: Long get() = (finishedAt - startedAt).coerceAtLeast(0)
}

/**
 * 备份运行历史：每次备份/恢复追加一行 JSONL，保留最近 [MAX_RECORDS] 条。
 *
 * 用文件而不是数据库表：这里只是流水账，读写都简单，也不与正在改 schema 的迁移并行冲突。
 * 写入失败只记日志、返回 false，绝不向上抛——历史是旁证，不能反过来让一次备份失败。
 */
@Singleton
class BackupRunHistoryStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val lock = Mutex()
    private var lineCount = -1

    /** 只需要读的调用方用它；每次写入后自动重新读一遍（历史上限 200 条，代价可忽略）。 */
    private val revision = MutableStateFlow(0)

    fun observe(limit: Int = MAX_RECORDS): Flow<List<BackupRunRecord>> =
        revision.map { recent(limit) }

    /**
     * 追加一条运行记录。返回是否写入成功；任何异常都被吞掉并记日志。
     *
     * [outcomes] 为空表示「没有远端目标」的运行（本地导出、本地恢复），
     * 此时总体状态只由 [errorSummary] 决定。
     */
    suspend fun append(
        kind: BackupRunKind,
        startedAt: Long,
        outcomes: List<BackupTargetOutcome> = emptyList(),
        errorSummary: String? = null,
        sizeBytes: Long = 0,
        finishedAt: Long = System.currentTimeMillis(),
    ): Boolean = withContext(Dispatchers.IO) {
        val record = BackupRunRecord(
            id = UUID.randomUUID().toString(),
            kind = kind,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = statusOf(outcomes, errorSummary),
            targets = outcomes,
            errorSummary = errorSummary,
            sizeBytes = sizeBytes,
        )
        lock.withLock {
            runCatching {
                dir().mkdirs()
                storeFile().appendText(JSON.encodeToString(BackupRunRecord.serializer(), record) + "\n")
                if (lineCount < 0) lineCount = countLines()
                lineCount += 1
                if (lineCount > COMPACT_THRESHOLD) compact()
                revision.value += 1
                true
            }.getOrElse {
                FileLogger.w(TAG, "备份历史写入失败（不影响备份主流程）", it)
                false
            }
        }
    }

    /** 新的在前。坏行跳过，不因为一行损坏丢掉整份历史。 */
    suspend fun recent(limit: Int = MAX_RECORDS): List<BackupRunRecord> = withContext(Dispatchers.IO) {
        val file = storeFile()
        if (!file.exists()) return@withContext emptyList()
        val lines = runCatching { file.readLines() }.getOrElse {
            FileLogger.w(TAG, "备份历史读取失败", it)
            return@withContext emptyList()
        }
        lines.asReversed().asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching { JSON.decodeFromString(BackupRunRecord.serializer(), line) }.getOrNull()
            }
            .take(limit)
            .toList()
    }

    suspend fun clear() {
        withContext(Dispatchers.IO) {
            lock.withLock {
                runCatching { storeFile().delete() }
                lineCount = 0
                revision.value += 1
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

    companion object {
        private const val TAG = "BackupHistory"
        private const val DIR_NAME = "backup-history"
        private const val STORE_NAME = "runs.jsonl"
        const val MAX_RECORDS = 200

        /** 超过上限再多留一段才整理，免得每写一条都重写整份文件。 */
        private const val COMPACT_THRESHOLD = MAX_RECORDS + 60
        private const val MAX_ERROR_CHARS = 200

        private val JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        /** 总体状态由逐目标结果推出；没有目标时只看有没有错误摘要。 */
        fun statusOf(outcomes: List<BackupTargetOutcome>, errorSummary: String?): BackupRunStatus = when {
            outcomes.isEmpty() -> if (errorSummary == null) BackupRunStatus.SUCCESS else BackupRunStatus.FAILED
            outcomes.all { it.succeeded } -> if (errorSummary == null) BackupRunStatus.SUCCESS else BackupRunStatus.PARTIAL
            outcomes.none { it.succeeded } -> BackupRunStatus.FAILED
            else -> BackupRunStatus.PARTIAL
        }

        /** 把一个目标的投递结果转成记录项；[error] 为空即成功。 */
        fun outcome(target: BackupTarget, error: Throwable? = null, remoteName: String? = null): BackupTargetOutcome =
            BackupTargetOutcome(
                targetId = target.id,
                targetName = target.name,
                targetType = target.type.name,
                succeeded = error == null,
                remoteName = remoteName,
                error = error?.let(::summarize),
            )

        /**
         * 错误摘要脱敏：URL 里的 userinfo（`https://user:pass@host/…`）截掉，
         * 再截到 [MAX_ERROR_CHARS]，免得凭据或超长响应体进历史文件。
         */
        fun summarize(error: Throwable): String {
            val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            val scrubbed = USERINFO.replace(raw, "://***@")
            return if (scrubbed.length <= MAX_ERROR_CHARS) scrubbed else scrubbed.take(MAX_ERROR_CHARS) + "…"
        }

        private val USERINFO = Regex("://[^/@\\s]+@")
    }
}
