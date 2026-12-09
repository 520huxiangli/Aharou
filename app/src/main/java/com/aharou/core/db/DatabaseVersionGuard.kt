package com.aharou.core.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.database.AgentDatabase
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 「库比本版 App 新」的启动前探测。
 *
 * ## 要防的是什么
 *
 * 用户装回旧版（或两个分支来回装）时，`aicode_agent_db` 的 `user_version` 比本版
 * [AgentDatabase.SCHEMA_VERSION] 大。Room 打开这样的库时找不到降级迁移（本仓只 addMigrations
 * 向上的路径、没有 destructive fallback），会在第一次 DAO 调用处抛
 * `IllegalStateException: A migration from N to M was required but not found`。
 *
 * 那条异常是从任意协程里冒出来的：可能是会话列表、可能是启动时的孤儿进程清扫，每个调用点都得
 * 兜一次，漏一个就是崩溃页。所以这里在 Room 构造之前先只读看一眼版本号——一旦是「来自更新的
 * 版本」，上层就能在打开库之前给出解释，而不是等某条业务链路炸掉。
 *
 * ## 边界（很重要）
 *
 * - **只读**：`OPEN_READONLY` 打开，读完立刻关闭；探测本身不可能改文件、不会触发迁移、不会丢表。
 * - **不阻塞启动**：所有失败（文件不存在、读不了、权限问题）一律当成「没发现异常」返回
 *   [Decision.PROCEED]，让 Room 照原样处理，绝不因此拦住启动。
 * - **不改数据库、不做破坏性迁移**。
 *
 * ## 接线状态
 *
 * 目前 [notifyIfNewer] 在 `AIEditorApp.onCreate` 的后台协程里调用：只做探测、记标记、写日志，
 * 然后**照常让 Room 打开**。真正「发现更新版本后不打开库」需要两处上层改动（不在本模块范围内，
 * 避免与其他在途改动抢同一批文件）：
 *
 * 1. `di/AgentModule.provideAgentDatabase`：构造 Room 之前查 [evaluate]，命中
 *    [Decision.NEWER_DB_DETECTED] 时提供一个「只读、不落库」的实现或抛一个可被上层识别的
 *    专用异常，而不是让 Room 自己去撞迁移失败。
 * 2. 一个引导页（或现有崩溃页的提示分支）读 [newerDatabaseDetected] / [lastDetectedOnDiskVersion]，
 *    告诉用户「这个数据库来自更新的版本，请装回新版；你的数据没有被改动」。
 *
 * 在 1、2 接上之前，本模块的价值是：把「为什么打不开库」提前变成一条明确的日志与一个可查询的
 * 标记，而不是一个没有上下文的 Room 异常。
 */
object DatabaseVersionGuard {

    private const val TAG = "DbVersionGuard"
    private const val PREFS_NAME = "db_version_guard"
    private const val KEY_NEWER = "newer_db_detected"
    private const val KEY_ON_DISK_VERSION = "on_disk_version"

    /** SQLite 文件头魔数，用于尾部兜底解析前的格式校验。 */
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** 探测结论。 */
    enum class Decision {
        /** 库不存在、版本不高于本版，或根本读不出来——都按正常路径继续。 */
        PROCEED,

        /** 库来自更新的版本：不要打开、不要迁移、不要删文件。 */
        NEWER_DB_DETECTED,
    }

    private val _newerDatabaseDetected = MutableStateFlow(false)

    /**
     * 本进程最近一次探测的结论，供 UI 层直接 collect。
     *
     * 冷启动时 [notifyIfNewer] 完成前是 false——调用方若要在启动早期就决定「打不打开库」，应改用
     * [evaluate] 的同步返回值，而不是等这条 Flow。
     */
    val newerDatabaseDetected: StateFlow<Boolean> = _newerDatabaseDetected.asStateFlow()

    /**
     * 只读读取库文件里的 `user_version`。
     *
     * 两级实现：先尝试 SQLite 只读打开（最准，含 WAL 里未 checkpoint 的改动）；打不开（WAL 的
     * `-shm` 已被清理、只读挂载等）再退回直接读文件头第 60~63 字节——这两处都是读取，任何一级
     * 失败都返回 null，由调用方按「没异常」处理。
     */
    fun readOnDiskVersion(context: Context): Int? {
        val file = runCatching { context.getDatabasePath(AgentDatabase.DATABASE_NAME) }.getOrNull() ?: return null
        if (!file.isFile) return null
        val viaSqlite = runCatching {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        }.getOrNull()
        if (viaSqlite != null) return viaSqlite
        return readVersionFromHeader(file)
    }

    /** 直接读 SQLite 文件头：偏移 60 处是 4 字节大端 user_version。只用于 SQLite 只读打开失败时。 */
    private fun readVersionFromHeader(file: File): Int? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 64L) return null
            val header = ByteArray(64)
            raf.readFully(header)
            if (!header.copyOfRange(0, SQLITE_MAGIC.size).contentEquals(SQLITE_MAGIC)) return null
            ByteBuffer.wrap(header, 60, 4).order(ByteOrder.BIG_ENDIAN).int
        }
    }.getOrNull()

    /** 磁盘版本是否高于本版 [AgentDatabase.SCHEMA_VERSION]。不读文件、不落任何状态，便于单测。 */
    fun isNewerThanCode(onDiskVersion: Int?): Boolean {
        val onDisk = onDiskVersion ?: return false
        return onDisk > AgentDatabase.SCHEMA_VERSION
    }

    /**
     * 启动期探测的同步结论：比本版新就返回 [Decision.NEWER_DB_DETECTED]。
     *
     * 纯查询，不写标记；上层若要「打开 Room 前先判断」，用这个。
     */
    fun evaluate(context: Context): Decision =
        if (isNewerThanCode(readOnDiskVersion(context))) Decision.NEWER_DB_DETECTED else Decision.PROCEED

    /**
     * 探测一次并把结论记到内存 Flow 与 SharedPreferences，同时写一条 WARN 日志。
     *
     * 供 `AIEditorApp` 启动后台调用（本来就在 IO 线程）。全部失败静默：探测出问题时返回
     * [Decision.PROCEED]，绝不抛、绝不阻塞启动。
     */
    fun notifyIfNewer(context: Context): Decision {
        val onDisk = runCatching { readOnDiskVersion(context) }.getOrNull()
        if (!isNewerThanCode(onDisk)) {
            _newerDatabaseDetected.value = false
            return Decision.PROCEED
        }
        _newerDatabaseDetected.value = true
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NEWER, true)
                .putInt(KEY_ON_DISK_VERSION, onDisk!!)
                .apply()
        }
        FileLogger.w(
            TAG,
            "数据库来自更新的版本：onDisk=$onDisk code=${AgentDatabase.SCHEMA_VERSION}；" +
                "不打开、不迁移、不删除，等待上层给出提示"
        )
        return Decision.NEWER_DB_DETECTED
    }

    /** 上一次探测到的磁盘版本（冷启动也能拿到）；没探测到过返回 null。 */
    fun lastDetectedOnDiskVersion(context: Context): Int? {
        val prefs = runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return null
        val version = prefs.getInt(KEY_ON_DISK_VERSION, 0)
        return if (prefs.getBoolean(KEY_NEWER, false) && version > 0) version else null
    }
}
