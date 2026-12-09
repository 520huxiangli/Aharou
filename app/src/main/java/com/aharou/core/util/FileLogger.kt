package com.aharou.core.util

import android.content.Context
import android.util.Log
import com.aharou.feature.vault.VaultRedactor
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 日志等级，由低到高。[NONE] 用作阈值时关闭一切输出（没有任何等级 ≥ NONE）。
 *
 * 顺序即严重程度：阈值 [FileLogger.minLevel] 之下的日志（logcat 与落盘）都会被丢弃。
 */
enum class LogLevel {
    VERBOSE, DEBUG, INFO, WARN, ERROR, NONE
}

/**
 * 把日志落盘到 App 的内部存储，方便在没有连接 adb 的情况下调试。
 *
 * 日志写到外部私有目录 `getExternalFilesDir/logs/` 下（不可用时回退到内部 `filesDir/logs/`），
 * 按天分文件（log-yyyy-MM-dd.txt）。外部私有目录可通过文件管理器在
 * `/storage/emulated/0/Android/data/<包名>/files/logs/` 直接查看，无需 root。
 * 所有写入都串行化到单线程后台执行，避免阻塞主线程与多线程交错。同时镜像一份到 [android.util.Log]。
 *
 * 支持按等级过滤：低于 [minLevel] 的日志（含 logcat 镜像与落盘）一律跳过。等级由
 * `LogSettingsRepository` 持久化、`AIEditorApp` 在启动与设置变更时通过 [setMinLevel] 同步。
 * 开发期默认 [LogLevel.VERBOSE]（全量记录）。
 *
 * 使用前需在 [Application.onCreate] 调用一次 [init]。
 */
object FileLogger {

    private const val TAG = "FileLogger"
    private const val MAX_AGE_DAYS = 7
    /**
     * 单个日志文件上限。抬到 32MB 是因为 VERBOSE 下一天能写几十 MB，而旧值 5MB 意味着
     * 一出事日志就早早轮转，现场被切碎；上限本身只决定「什么时候开始丢最早的日志」。
     */
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    /** 超限后保留的尾部字节数：正好一半，够覆盖一次崩溃前后的完整现场。 */
    private const val ROTATE_KEEP_BYTES = MAX_FILE_BYTES / 2L
    /** 合并 flush 的延迟：一批日志写完静默这么久即落盘。ERROR 级不等延迟，立即落。 */
    private const val FLUSH_DELAY_MS = 500L

    /** 单线程串行执行全部落盘动作，同时用作延迟合并 flush 的调度器。 */
    private val ioExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "file-logger").apply { isDaemon = true }
    }
    private val fileNameFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(java.time.ZoneId.systemDefault())
    /** 日期参数参与拼文件名，必须严格校验，否则模型传 `../../x` 就成了路径穿越。 */
    private val logDateRegex = Regex("""\d{4}-\d{2}-\d{2}""")
    private val timestampFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneId.systemDefault())

    @Volatile
    private var logDir: File? = null

    // 以下字段仅由 ioExecutor 单线程访问，无需同步。
    private var writer: java.io.BufferedWriter? = null
    private var writerDate: String? = null
    private var flushScheduled = false
    /** 轮转失败后的跳过阈值：文件不超过它就不再尝试，防止每行日志都做一次大复制。 */
    private var rotationSkipBelowBytes = 0L

    /** 当前最低记录等级；低于它的日志一律跳过。默认按构建类型：debug=VERBOSE（开发期全量），release=INFO。 */
    @Volatile
    var minLevel: LogLevel = LogLevel.VERBOSE
        private set

    /** 设置最低记录等级（线程安全）。由设置项/启动同步调用。 */
    fun setMinLevel(level: LogLevel) {
        if (minLevel != level) {
            minLevel = level
            // 等级变更本身用 logcat 记录，避免被新阈值过滤掉
            Log.i(TAG, "日志等级切换为 $level")
        }
    }

    private fun shouldLog(level: LogLevel): Boolean = level.ordinal >= minLevel.ordinal

    /**
     * 是否已整体关闭日志（NONE）。
     *
     * 按会话归档的 [AILogger] 沿用同一开关：两者虽然独立存储，但对用户就是一个「日志」开关，
     * 设置页写着「NONE 关闭日志」却只关一半，用户会以为清理完就安全了。
     */
    fun isSilenced(): Boolean = minLevel == LogLevel.NONE

    /** 初始化日志目录。重复调用安全。 */
    fun init(context: Context) {
        if (logDir != null) return
        // 优先外部私有目录，便于用户用文件管理器查看；不可用时回退内部存储。
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs").apply { mkdirs() }
        logDir = dir
        // 默认等级按构建类型兜底：release 不开全量 VERBOSE（AI 高频工具日志会持续刷盘）。
        // 仅当从未设置过时生效——用户/持久化设置随后经 setMinLevel 覆盖，永远优先。
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (minLevel == LogLevel.VERBOSE) {
            minLevel = if (debuggable) LogLevel.VERBOSE else LogLevel.INFO
        }
        ioExecutor.execute { cleanupOldLogs(dir) }
        i(TAG, "FileLogger 初始化完成，日志目录: ${dir.absolutePath}")
    }

    fun v(tag: String, message: String) {
        if (!shouldLog(LogLevel.VERBOSE)) return
        Log.v(tag, message)
        write("VERBOSE", tag, message, null)
    }

    fun d(tag: String, message: String) {
        if (!shouldLog(LogLevel.DEBUG)) return
        Log.d(tag, message)
        write("DEBUG", tag, message, null)
    }

    fun i(tag: String, message: String) {
        if (!shouldLog(LogLevel.INFO)) return
        Log.i(tag, message)
        write("INFO", tag, message, null)
    }

    /**
     * 阶段内存检查点：排查偶发 OOM 时记录某阶段「开始/就绪」时的堆占用与耗时，事后可把 OOM 归因到具体阶段。
     *
     * 默认开销极小：先过 [shouldLog]，等级不够时连 Runtime 查询与字符串拼接都不做；通过时只读
     * [Runtime] 的 total/free/maxMemory（常量级、不触发 GC），绝不主动 GC 或遍历堆。
     * 调用方只能传阶段名与量级，禁止把提示词/消息正文等用户数据拼进 [details]。
     */
    internal fun memoryCheckpoint(
        tag: String,
        stage: String,
        elapsedMs: Long? = null,
        details: String = ""
    ) {
        if (!shouldLog(LogLevel.INFO)) return
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024
        val maxMb = runtime.maxMemory() / 1024 / 1024
        i(tag, buildString {
            append("[memory] stage=").append(stage)
            append(" heap=").append(usedMb).append('/').append(maxMb).append("MB")
            if (elapsedMs != null) append(" elapsedMs=").append(elapsedMs)
            if (details.isNotEmpty()) append(' ').append(details)
        })
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (!shouldLog(LogLevel.WARN)) return
        Log.w(tag, message, throwable)
        write("WARN", tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (!shouldLog(LogLevel.ERROR)) return
        Log.e(tag, message, throwable)
        write("ERROR", tag, message, throwable)
    }

    /** 日志目录（未初始化时为 null）。供崩溃 tombstone 等附属文件与主日志放在一起。 */
    fun logDirectory(): File? = logDir

    /** 删除指定日志文件；文件名按 basename 取，不接受带路径的输入。 */
    fun deleteLogFile(fileName: String): Boolean {
        val dir = logDir ?: return false
        val file = File(dir, File(fileName).name)
        return runCatching { file.isFile && file.delete() }.getOrDefault(false)
    }
    /** 返回当前所有日志文件，按文件名（即日期）排序，供"查看日志"等界面使用。 */
    fun listLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.startsWith("log-") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /** 一份日志的读取结果：文件、总行数、命中行数、实际返回行数与正文（尾部优先）。 */
    data class LogRead(
        val fileName: String,
        val totalLines: Int,
        val matchedLines: Int,
        val returnedLines: Int,
        val text: String,
    )

    /**
     * 读一份日志的尾部，供 config 通道的 `logs` 动作取用。
     *
     * 读之前先 [flushSync]：写入端是合并 500ms 才落盘的，不冲一下会漏掉刚发生的那些行——
     * 排查现场时缺的往往正是最后几行。单个文件超过 [MAX_FILE_BYTES] 会被裁剪成「最近一半」，
     * 所以这里读到的始终是当前这一份的最新内容。
     *
     * @param date `yyyy-MM-dd`，缺省今天。只认这一种格式（它要拼进文件名）。
     * @param query 关键词过滤，大小写不敏感；空或空白则不过滤。
     * @param limit 最多返回多少行，从尾部取；调用方负责夹上限。
     * @return 日期非法、未初始化或文件不存在时返回 null。
     */
    fun readLogTail(date: String?, query: String?, limit: Int): LogRead? {
        val dir = logDir ?: return null
        val day = date?.trim()?.takeIf { it.isNotEmpty() } ?: java.time.LocalDate.now().toString()
        if (!logDateRegex.matches(day)) return null
        val file = File(dir, "log-$day.txt")
        if (!file.isFile) return null
        flushSync()
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        val needle = query?.trim()?.takeIf { it.isNotEmpty() }
        val matched = if (needle == null) lines else lines.filter { it.contains(needle, ignoreCase = true) }
        val taken = if (matched.size > limit) matched.takeLast(limit) else matched
        return LogRead("log-$day.txt", lines.size, matched.size, taken.size, taken.joinToString("\n"))
    }

    /**
     * 删除全部日志文件，返回释放的字节数。
     *
     * 删除动作必须排到 [ioExecutor] 上：当天的文件正被 [writer] 持有句柄，不先关闭并清掉日期标记，
     * 后续写入会继续落进已删除的 inode，日志静默丢失直到跨天换文件。
     */
    fun clearLogs(): Long {
        val dir = logDir ?: return 0L
        val freed = java.util.concurrent.atomic.AtomicLong(0)
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            runCatching {
                writer?.close()
                writer = null
                writerDate = null
                flushScheduled = false
                dir.listFiles { f -> f.isFile && f.name.startsWith("log-") }?.forEach { file ->
                    val size = file.length()
                    if (file.delete()) freed.addAndGet(size)
                }
            }.onFailure { Log.e(TAG, "清空日志失败", it) }
            latch.countDown()
        }
        runCatching { latch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        return freed.get()
    }

    private fun write(level: String, tag: String, message: String, throwable: Throwable?) {
        val dir = logDir ?: return // 未初始化则只走 logcat，不落盘
        // 时间戳仍在调用点取：入队顺序就是时间顺序，排队延迟不该让日志时间戳整体后移。
        val now = java.time.Instant.now()
        ioExecutor.execute {
            runCatching {
                // 脱敏与拼行一起放在这里：调用方可能是 UI / 网络回调线程，媒体脱敏要扫整串、
                // 凭据脱敏要查库，几十 KB 的正文留在调用方线程上就是一次可见的卡顿。
                // 落盘前先过媒体脱敏（防超大 base64 撑爆按天日志文件），再过一层凭据库脱敏
                // （防 vault 真值被拼进日志）；logcat 仍打印原样（有系统截断保护）。
                val redacted = VaultRedactor.redact(MediaRedactor.redact(message))
                val line = buildString {
                    append(timestampFormat.format(now))
                    append(" ").append(level)
                    append(" [").append(tag).append("] ")
                    append(redacted)
                    if (throwable != null) {
                        append("\n").append(stackTraceToString(throwable))
                    }
                    append("\n")
                }
                val date = fileNameFormat.format(now)
                val file = File(dir, "log-$date.txt")
                // 跨天换文件；单文件超上限则裁掉最早的一半、保留尾部后重开。writer 仅本线程访问。
                // 一律追加打开：进程重启、同一天二次启动都不能清掉已写下的日志。
                if (writerDate != date) {
                    writer?.close()
                    writer = FileOutputStream(file, true).bufferedWriter()
                    writerDate = date
                } else if (file.length() > MAX_FILE_BYTES) {
                    writer?.close()
                    rotateKeepingTail(file)
                    writer = FileOutputStream(file, true).bufferedWriter()
                }
                writer?.append(line)
                // ERROR 立即落盘；其余合并到 FLUSH_DELAY_MS 后统一 flush。
                // 缓冲期间进程被系统杀掉会丢最后这几百毫秒的日志，不能再攒到更大的阈值。
                if (level == "ERROR") {
                    flushWriter()
                } else if (!flushScheduled) {
                    flushScheduled = true
                    ioExecutor.schedule({ runCatching { flushWriter() } }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
                }
            }.onFailure {
                Log.e(TAG, "写入日志失败", it)
            }
        }
    }

    /**
     * 单文件超限时保留「最新的一半」，而不是整份清空。
     *
     * 以前这里 writeText 一行提示就覆盖全文件：可出事时最需要的恰恰是刚写下的最后几行，
     * 而文件涨到上限往往正是崩溃前一刻刷屏所致。现在把尾部 [ROTATE_KEEP_BYTES] 逐块复制到
     * 同目录临时文件、再原子 rename 覆盖：
     * - 64KB 缓冲流式复制，不把几十 MB 读进内存；
     * - 同目录 rename 在同一文件系统内是原子的，中途被杀也不会留下半份日志；
     * - 只在本线程调用（writer 句柄刚关闭），日期与按天轮转逻辑不变。
     */
    private fun rotateKeepingTail(file: File) {
        if (rotationSkipBelowBytes > 0L && file.length() <= rotationSkipBelowBytes) return
        val size = file.length()
        if (size <= ROTATE_KEEP_BYTES) return
        // 临时文件名加前导点：不进「log-」前缀，日志列表、按天清理与 readLogTail 都不会误认它。
        val tmp = File(file.parentFile, ".${file.name}.rotating")
        runCatching {
            FileInputStream(file).use { input ->
                var skipLeft = size - ROTATE_KEEP_BYTES
                while (skipLeft > 0) {
                    val skipped = input.skip(skipLeft)
                    // skip 可能提前返回 0；继续循环会空转，直接放弃并保留原文件更安全。
                    if (skipped <= 0) error("日志尾部定位失败")
                    skipLeft -= skipped
                }
                FileOutputStream(tmp, false).use { output ->
                    val header = "--- 日志文件超过 ${MAX_FILE_BYTES / 1024 / 1024}MB，已保留最近 " +
                        "${ROTATE_KEEP_BYTES / 1024 / 1024}MB ---\n"
                    output.write(header.toByteArray())
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
            if (!tmp.renameTo(file)) {
                // 个别 ROM 对同目录 rename 有限制：退回整段复制覆盖，日志一样不丢。
                FileInputStream(tmp).use { input ->
                    FileOutputStream(file, false).use { output -> input.copyTo(output) }
                }
                tmp.delete()
            }
            rotationSkipBelowBytes = 0L
        }.onFailure {
            tmp.delete()
            // 失败时保留原文件；把「跳过阈值」抬到当前大小之上，避免每写一行都重试一次几十 MB 的复制。
            rotationSkipBelowBytes = size + MAX_FILE_BYTES / 4L
            Log.e(TAG, "日志轮转失败，暂时保留原文件", it)
        }
    }

    /**
     * 同步 flush 缓冲日志（崩溃处理器等紧急路径调用）。
     * 提交到 ioExecutor 队列尾部执行，保证此前排队的追加都已落盘；调用方线程最多阻塞 2s。
     */
    fun flushSync() {
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            flushWriter()
            latch.countDown()
        }
        runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
    }

    /** 把缓冲日志推到底层文件。只允许在 [ioExecutor] 单线程上调用。 */
    private fun flushWriter() {
        runCatching { writer?.flush() }
        flushScheduled = false
    }

    private fun stackTraceToString(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString().trimEnd()
    }

    /** 删除超过 [MAX_AGE_DAYS] 天的日志文件。 */
    private fun cleanupOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_DAYS * 24L * 60 * 60 * 1000
        dir.listFiles { f -> f.isFile && f.name.startsWith("log-") }?.forEach { file ->
            if (file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }
}
