package com.aharou.feature.agent.domain.tool.file

import com.aharou.feature.agent.domain.container.ContainerMountWriteGuard
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.inbox.SharedInbox
import com.aharou.feature.agent.domain.inbox.SharedInboxEvents
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.subagent.WriteLease
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.PendingToolPermission
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.agent.domain.tool.STALE_FILE_CODE
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.WorkspaceFileLock
import com.aharou.feature.agent.domain.tool.staleFileMessage
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LineDiff
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

private const val TAG = "FileTools"

/**
 * 单个文件工具（writeFile / editFile）单次能处理的文件字节上限。
 * 取 8MB：编辑要整篇载入内存做匹配、写入也要整篇进内存，再大在移动端就有 OOM 风险；
 * 8MB 已覆盖绝大多数源码与配置文本，更大的文件应交给 Bash 侧工具流式处理。
 */
internal const val MAX_FILE_TOOL_BYTES = 8L * 1024 * 1024

/**
 * 文件工具单次读/写/编辑操作的超时上限。
 * 取 120 秒：文件工具与 Bash 命令执行是两条独立的超时路径，这里只兜住文件自身的阻塞/死锁
 * （尤其远程 SFTP 断流），既要挡住永久挂起，又要容忍慢链路写满上面的 8MB 上限。
 */
internal const val FILE_TOOL_TIMEOUT_MS = 120_000L

/**
 * 在 [FILE_TOOL_TIMEOUT_MS] 内执行一次阻塞文件操作；超时返回 null。
 * 用 runInterruptible 把超时转成线程中断，尽量让卡在阻塞 IO 上的实现（SFTP 等）能被打断；
 * 实现不响应中断时调用方仍能按时拿到 null 并返回可读的超时错误，不会永久挂起。
 */
internal suspend fun <T> runFileOpWithTimeout(block: () -> T): T? = try {
    withTimeoutOrNull(FILE_TOOL_TIMEOUT_MS) {
        runInterruptible(Dispatchers.IO) { block() }
    }
} catch (ignored: InterruptedException) {
    null
}

/**
 * UTF-8 字节长度，避免为「量一下大小」而 toByteArray 复制整篇内容（超大内容上等于内存翻倍）。
 * 代理对按 4 字节计：高位代理不计、低位代理计 4。
 */
private fun String.utf8ByteLength(): Long {
    var bytes = 0L
    for (ch in this) {
        bytes += when {
            ch.code < 0x80 -> 1
            ch.code < 0x800 -> 2
            Character.isHighSurrogate(ch) -> 0
            Character.isLowSurrogate(ch) -> 4
            else -> 3
        }
    }
    return bytes
}

class ReadFileTool @Inject constructor(
    private val fileAccess: FileAccessProvider,
    private val versions: FileVersionRegistry
) : AgentTool() {
    override val name = "readFile"
    override val description = "读取文件内容（工作区文件或容器绝对路径的系统文件）。单次读取有行数与字节上限，超出可用 start_line 分段续读。"
    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val parameters = mapOf(
        "path" to ToolParameter("path", ParameterType.STRING, "文件路径：~/workspace/... 为项目文件；其它绝对路径（如 /etc/...、/root/...）为容器系统文件。", required = true),
        "ranges" to ToolParameter("ranges", ParameterType.STRING, "同文件多段行号，如 3-9,24,60-72。按行号排序合并，不能与 start_line/end_line 同传。", required = false),
        "start_line" to ToolParameter("start_line", ParameterType.INTEGER, "开始行号（从 1 计）。", required = false),
        "end_line" to ToolParameter("end_line", ParameterType.INTEGER, "结束行号；与 start_line 的跨度最多 2000 行，超出按 2000 行截断。", required = false)
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        // 会话绑定的工作区：本会话的文件操作只落在自己的工作区，不跟着全局切换走
        val access = fileAccess.forWorkspace(context.projectRoot)
        val result = performRead(access, args)
        // 只有成功读取才登记版本；读失败（文件不存在/过大）时没有可信基线，登记反而会让后续写入被误判为过期。
        if (result is ToolResult.Success) {
            args["path"]?.jsonPrimitive?.contentOrNull?.let { path ->
                recordVersion(access, path, context.sessionId)
            }
        }
        return result
    }

    /**
     * 登记读到的版本。失败一律忽略——这里只是为后续写入建立基线，登记不上最多退化成「没读过就写」的
     * 放行语义，不应让一次成功的读取因为登记失败而报错。
     */
    private suspend fun recordVersion(access: FileAccessProvider, path: String, sessionId: String?) {
        runCatching { runFileOpWithTimeout { access.fingerprint(path) } }
            .onFailure { FileLogger.w(TAG, "read_file 登记版本失败: $path", it) }
            .getOrNull()
            ?.let { versions.record(sessionId, access.toDisplayPath(path), it) }
    }

    /** 真正的读取逻辑（不涉及版本登记）；成功时由调用方登记版本来建立后续写入的基线。 */
    private suspend fun performRead(access: FileAccessProvider, args: Map<String, JsonElement>): ToolResult {
        return try {
            val path = args["path"]?.jsonPrimitive?.contentOrNull ?: run {
                FileLogger.w(TAG, "read_file 缺少 path 参数")
                return ToolResult.Error("路径参数缺失", "MISSING_PATH")
            }
            FileLogger.d(TAG, "read_file path=$path")

            if (!access.exists(path)) {
                FileLogger.w(TAG, "read_file 文件不存在: $path")
                return ToolResult.Error("文件不存在: $path", "FILE_NOT_FOUND")
            }

            if ("ranges" in args) {
                val raw = (args["ranges"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val ranges = raw?.let(::parseReadRanges)
                if (ranges == null || "start_line" in args || "end_line" in args) {
                    return ToolResult.Error("ranges: 3-9,24,60-72; start_line/end_line excluded", "INVALID_ARGS")
                }
                return runFileOpWithTimeout {
                    readRanges(access.readLines(path), ranges, MAX_LINES, MAX_BYTES)
                } ?: ToolResult.Error("readFile: $path", "TIMEOUT")
            }
            val startLine = args["start_line"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1) ?: 1
            val requestedEnd = args["end_line"]?.jsonPrimitive?.intOrNull
            // 行窗口上界：显式 end_line 与 start_line+MAX_LINES 取较小值，缺省则按 MAX_LINES 上限。
            val lineCap = startLine + MAX_LINES - 1
            val endCap = if (requestedEnd != null) minOf(requestedEnd, lineCap) else lineCap

            // 逐行流式读取，避免 readText() 整篇进内存导致移动端 OOM；
            // 只保留 [startLine, endCap] 窗口，并在累计字节超过 MAX_BYTES 时提前停止。
            // 走 IO 线程：本地 File 读与远程 exec 流的阻塞读写都不应占着调用方线程。
            val sb = StringBuilder()
            var totalLines = 0
            var emittedLines = 0
            var byteCount = 0
            var truncatedByBytes = false
            var firstLineClipped = false
            var lineNo = 0
            // 除 runFileOpWithTimeout 的硬超时外，再按行检查截止时间：本地大文件逐行读不响应线程中断，
            // 靠这个截止时间让循环在读完当前行后主动收手，不至于把整文件读完才返回。
            val deadline = System.currentTimeMillis() + FILE_TOOL_TIMEOUT_MS
            var timedOut = false
            val readFinished = runFileOpWithTimeout {
                for (line in access.readLines(path)) {
                    if (System.currentTimeMillis() > deadline) {
                        timedOut = true
                        break
                    }
                    lineNo++
                    totalLines = lineNo
                    if (lineNo < startLine) continue
                    // 已越过窗口，但仍需继续计数以得到准确 total_lines。
                    if (lineNo > endCap) continue
                    if (!truncatedByBytes) {
                        val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
                        if (byteCount + lineBytes > MAX_BYTES) {
                            // 首行就超限时也不例外：整行塞进去等于把一条超大单行同时灌进内存和上下文。
                            if (emittedLines == 0) {
                                val clipped = line.clipToBytes(MAX_BYTES)
                                sb.append(clipped)
                                byteCount += clipped.toByteArray(Charsets.UTF_8).size
                                emittedLines++
                                firstLineClipped = true
                            }
                            truncatedByBytes = true
                        } else {
                            if (emittedLines > 0) sb.append('\n')
                            sb.append(line)
                            byteCount += lineBytes
                            emittedLines++
                        }
                    }
                }
            }
            if (readFinished == null || timedOut) {
                FileLogger.w(TAG, "read_file 超时（>${FILE_TOOL_TIMEOUT_MS}ms）: $path")
                return ToolResult.Error(
                    "读取文件超时（超过 ${FILE_TOOL_TIMEOUT_MS / 1000} 秒仍未返回），请缩小读取范围或改用 Bash 工具",
                    "TIMEOUT"
                )
            }

            val lastEmittedLine = startLine + emittedLines - 1
            // 用户想要的窗口末行：给了 end_line 取 min(end_line, EOF)，否则到 EOF。
            // 我们只发到了 lastEmittedLine，若它落在窗口末行之前，说明被截断、还有内容可读。
            val wantedEnd = if (requestedEnd != null) minOf(requestedEnd, totalLines) else totalLines
            val truncated = (emittedLines > 0 && lastEmittedLine < wantedEnd) || firstLineClipped
            val note = when {
                !truncated -> null
                firstLineClipped -> "第 $startLine 行本身就超过 ${MAX_BYTES / 1024}KB 上限，该行内容已被截断返回。"
                truncatedByBytes -> "已达 ${MAX_BYTES / 1024}KB 上限被截断；从第 ${lastEmittedLine + 1} 行起用 start_line 继续读取。"
                else -> "已达 $MAX_LINES 行上限被截断；从第 ${lastEmittedLine + 1} 行起用 start_line 继续读取。"
            }

            FileLogger.v(TAG, "read_file 成功 path=$path total=$totalLines emitted=$emittedLines bytes=$byteCount truncated=$truncated")
            val resultMap = mutableMapOf<String, JsonElement>(
                "content" to JsonPrimitive(sb.toString()),
                "total_lines" to JsonPrimitive(totalLines),
                "start_line" to JsonPrimitive(startLine),
                "end_line" to JsonPrimitive(maxOf(lastEmittedLine, startLine - 1)),
                "read_lines" to JsonPrimitive(emittedLines),
                "truncated" to JsonPrimitive(truncated)
            )
            if (note != null) resultMap["note"] = JsonPrimitive(note)
            ToolResult.Success(JsonObject(resultMap))
        } catch (e: Exception) {
            FileLogger.e(TAG, "read_file 异常", e)
            ToolResult.Error(e.message ?: "读取文件失败", "READ_ERROR")
        }
    }

    private companion object {
        /** 单次最多返回的行数，超出截断并提示用 start_line 续读。 */
        const val MAX_LINES = 2000
        /** 单次最多返回的字节数（UTF-8，约 200KB），防止超大行撑爆内存/上下文。 */
        const val MAX_BYTES = 200 * 1024

        /** 按 UTF-8 字节数截断字符串（用于超大单行）；截到多字节字符中间时以替换字符收尾。 */
        private fun String.clipToBytes(maxBytes: Int): String {
            val bytes = toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBytes) return this
            return String(bytes, 0, maxBytes, Charsets.UTF_8)
        }
    }
}

/**
 * 写入整个文件，文件不存在时会自动创建（含父目录）。
 *
 * 通过 overwrite 参数吸收了旧 create_file 的「不覆盖已有文件」语义：
 * overwrite=false 且目标已存在时报错，可用于安全地新建文件。
 *
 * ### 并发保护
 *
 * 覆盖已有文件时做写前版本校验（[FileVersionRegistry]）：若模型上次读到的内容与磁盘当前内容不一致，
 * 说明文件已被其他会话或用户改过，**拒绝覆盖**并提示重新读取。新建文件不做校验（没有可比较的旧版本）。
 * 校验与写入都在 [WorkspaceFileLock] 内进行。
 */
class WriteFileTool @Inject constructor(
    private val fileAccess: FileAccessProvider,
    private val fileLock: WorkspaceFileLock,
    private val versions: FileVersionRegistry,
    private val inboxEvents: SharedInboxEvents,
    private val writeLease: SubAgentWriteLease,
    private val sessionUseCase: SessionUseCase,
    private val eventBus: SubAgentEventBus,
    private val profileResolver: ContainerProfileResolver,
    private val homeResolver: PathHomeResolver,
    private val executionMode: ExecutionModeHolder
) : AgentTool() {
    override val name = "writeFile"
    override val description = "写入完整文件内容，文件不存在时自动创建（含父目录）。局部修改请用 editFile。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.WRITE_WORKSPACE)
    override val parameters = mapOf(
        "path" to ToolParameter("path", ParameterType.STRING, "文件路径：~/workspace/... 为项目文件；其它绝对路径（如 /etc/...、/root/...）为容器系统文件。", required = true),
        "content" to ToolParameter("content", ParameterType.STRING, "文件内容", required = true),
        "overwrite" to ToolParameter("overwrite", ParameterType.BOOLEAN, "目标已存在时是否覆盖。默认 true；设为 false 时若文件已存在则报错。", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: "未知文件"
        val content = args["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认写入文件",
            summary = "AI 请求写入 $path",
            details = "字符数：${content.length}\n行数：${content.lines().size}\n允许覆盖：${if (overwrite) "是" else "否"}",
            argsPreview = argsPreview
        )
    }

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        // 会话绑定的工作区：本会话的文件操作只落在自己的工作区，不跟着全局切换走
        val access = fileAccess.forWorkspace(context.projectRoot)
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: run {
            FileLogger.w(TAG, "write_file 缺少 path 参数")
            return ToolResult.Error("路径参数缺失", "MISSING_PATH")
        }
        readOnlyMountDenial(path, context.projectRoot)?.let { return it }
        val result = withWriteGuards(access, path, context.sessionId) {
            // 实时查租约：grant 可能在本轮中途追加过路径，而 context.writePaths 是轮首快照，
            // 读快照会让主会话的 grant 对正在跑的轮次不生效。未登记时退回快照（主会话为 null）。
            performWrite(
                access, path, args,
                writeLease.pathsFor(context.sessionId) ?: context.writePaths,
                context.sessionId, context.projectRoot
            )
        }
        if (result is ToolResult.Success && SharedInbox.isInboxPath(path)) inboxEvents.notifyChanged()
        return result
    }

    /**
     * 只读挂载判定：路径落在用户标了只读的额外绑定里时返回工具错误，其余一律放行。
     *
     * 判定自身失败（拿不到 profile、路径解析不了）也放行——这层是辅助保护，
     * 不能因为它自己出错就挡住本来能写的文件。
     */
    private fun readOnlyMountDenial(path: String, projectRoot: String): ToolResult.Error? {
        // 只读挂载是本地 proot 的概念：远程 SSH 下路径在服务器上，和本地绑定无关，不能拿本地的表去拦。
        if (executionMode.currentMode() == ExecutionMode.REMOTE_SSH) return null
        return runCatching {
            ContainerMountWriteGuard.denialForPath(
                path,
                profileResolver.forWorkspace(projectRoot),
                homeResolver.home()
            )
        }.getOrNull()?.let { ToolResult.Error(it.message, "READ_ONLY_MOUNT") }
    }

    /**
     * 并发保护外壳：版本预检 → 加路径锁 → 锁内复检并执行 → 更新登记。
     * 新建文件（existedBefore=false）无旧版本可比，校验直接放行。
     */
    private suspend fun withWriteGuards(
        access: FileAccessProvider,
        path: String,
        sessionId: String?,
        block: suspend () -> ToolResult
    ): ToolResult {
        val key = access.toDisplayPath(path)
        val existedBefore = access.exists(path)
        checkVersion(access, path, key, sessionId, existedBefore)?.let { return it }

        return fileLock.withLock(key) {
            checkVersion(access, path, key, sessionId, existedBefore)?.let { return@withLock it }
            val result = block()
            // 写成功后登记新版本；登记失败不能把已成功的写入报成失败（写已落盘，最坏只是退化成未登记）。
            if (result is ToolResult.Success) {
                recordVersion(access, path, key, sessionId)
            }
            result
        }
    }

    /**
     * 版本比对。返回 null 表示可以继续，返回 Error 表示内容已过期、拒绝写入。
     *
     * [existed] 为 false（新建文件）时直接放行：没有旧版本可比较，登记表里的任何记录也不代表
     * "这个文件曾经存在过"。**fail-open**：拿不到当前指纹时放行并记日志。
     */
    private suspend fun checkVersion(
        access: FileAccessProvider,
        path: String,
        key: String,
        sessionId: String?,
        existed: Boolean
    ): ToolResult? {
        if (!existed) return null
        val recorded = versions.get(sessionId, key) ?: return null
        val current = runCatching { runFileOpWithTimeout { access.fingerprint(path) } }
            .onFailure { FileLogger.w(TAG, "write_file 无法计算当前指纹，跳过版本校验: $key", it) }
            .getOrNull() ?: return null
        if (recorded == current) return null
        FileLogger.w(TAG, "write_file 拒绝过期写: $key（记录版本与当前不一致）")
        // 带上冲突来源：模型不用把整文件重读一遍才知道是谁改的、改完多少行。
        val writer = versions.lastWriter(key)
        val currentLines = runCatching { runFileOpWithTimeout { access.readLines(path).count() } }.getOrNull()
        return ToolResult.Error(staleFileMessage(key, writer, currentLines), STALE_FILE_CODE)
    }

    /** 写成功后登记新指纹。登记失败只记日志，不改变写入结果。 */
    private suspend fun recordVersion(access: FileAccessProvider, path: String, key: String, sessionId: String?) {
        runCatching { runFileOpWithTimeout { access.fingerprint(path) } }
            .onFailure { FileLogger.w(TAG, "write_file 写后登记版本失败: $key", it) }
            .getOrNull()
            ?.let {
                versions.record(sessionId, key, it)
                versions.recordWriter(key, sessionId?.takeIf { id -> id.isNotBlank() } ?: "未知会话")
            }
    }

    /** 已推给父会话的「会话+路径」，避免子代理反复重试同一处时刷屏。 */
    private val deniedNotified = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 子代理写入被租约拒绝时直接推一条给父会话：撞车就发生在它反复重试的那几秒里，
     * 等模型自己想起 messageParent 时，多半已经闷头绕道或放弃了。
     */
    private suspend fun notifyLeaseDenied(sessionId: String?, path: String, reason: String) {
        val id = sessionId?.takeIf { it.isNotBlank() } ?: return
        val parentId = sessionUseCase.getSessionById(id)?.parentId?.takeIf { it.isNotBlank() } ?: return
        if (!deniedNotified.add("$id|$path")) return
        eventBus.emit(
            SubAgentEvent(
                subSessionId = id,
                parentSessionId = parentId,
                type = SubAgentEventType.MESSAGE_FROM_SUB,
                detail = "写入被拒：$path\n$reason\n请父会话决定：停掉占用方、grant 追加范围，或自己写这部分。"
            )
        )
    }

    /** 真正的写入逻辑：不涉及锁与版本，纯粹按 [args] 完成一次整文件写。 */
    private suspend fun performWrite(
        access: FileAccessProvider,
        path: String,
        args: Map<String, JsonElement>,
        writePaths: Set<String>?,
        sessionId: String?,
        workspaceRoot: String?
    ): ToolResult {
        return try {
            WriteLease.denialReason(writePaths, path, sessionId, workspaceRoot)?.let { reason ->
                FileLogger.w(TAG, "write_file 被写路径租约拒绝: $path ($reason)")
                notifyLeaseDenied(sessionId, path, reason)
                return ToolResult.Error("${WriteLease.DENIAL_PREFIX}：$reason", "WRITE_LEASE_DENIED")
            }

            val content = args["content"]?.jsonPrimitive?.contentOrNull ?: ""
            val overwrite = args["overwrite"]?.jsonPrimitive?.booleanOrNull ?: true

            val contentBytes = content.utf8ByteLength()
            if (contentBytes > MAX_FILE_TOOL_BYTES) {
                FileLogger.w(TAG, "write_file 内容过大: $path ($contentBytes 字节)")
                return ToolResult.Error(
                    "写入内容 $contentBytes 字节，超过 writeFile 的 ${MAX_FILE_TOOL_BYTES / 1024 / 1024}MB 上限；" +
                        "请拆分为多个文件，或用 Bash 工具分块写入",
                    "FILE_TOO_LARGE"
                )
            }

            FileLogger.d(TAG, "write_file path=$path (${content.length} 字符, overwrite=$overwrite)")
            val existed = access.exists(path)
            if (existed && !overwrite) {
                FileLogger.w(TAG, "write_file 文件已存在且 overwrite=false: $path")
                return ToolResult.Error("文件已存在: $path（overwrite=false）", "FILE_EXISTS")
            }

            // 写前留存旧内容，供生成「旧→新」差异（与 edit_file 同构，UI 据此渲染彩色 diff）。
            // 写前留存旧内容，供生成「旧→新」差异（与 edit_file 同构，UI 据此渲染彩色 diff）。
            // 旧文件过大时不读：读进来只为算差异，代价却是整篇驻留内存，不划算。
            val oldContent = if (
                existed &&
                runCatching { access.fileSize(path) }.getOrDefault(0L) <= MAX_DIFF_SOURCE_BYTES
            ) {
                // 旧内容只用于生成差异：读取失败或超时就放弃差异（退化为「整体新增」），不让辅助步骤挡住主写入。
                runCatching { runFileOpWithTimeout { access.readFile(path) } }.getOrNull().orEmpty()
            } else {
                ""
            }

            val writeFinished = runFileOpWithTimeout { access.writeFile(path, content, overwrite = true) }
            if (writeFinished == null) {
                FileLogger.w(TAG, "write_file 超时（>${FILE_TOOL_TIMEOUT_MS}ms）: $path")
                return ToolResult.Error(
                    "写入文件超时（超过 ${FILE_TOOL_TIMEOUT_MS / 1000} 秒仍未返回）：$path",
                    "TIMEOUT"
                )
            }

            // 生成统一差异文本：新建文件按「整体新增」呈现（旧内容视为空，避免一行伪删除）；
            // 覆盖写则计算旧→新的行级增删。LineDiff 为 O(n·m) 内存，超大文件重写时跳过 LCS、
            // 退化为整体新增，防止移动端因构造 DP 表而 OOM。
            val diff = buildWriteDiff(existed, oldContent, content)
            val added = diff.lines().count { it.startsWith("+") }
            val removed = diff.lines().count { it.startsWith("-") }
            val hunksJson = JsonArray(listOf(
                JsonObject(mapOf(
                    "start_line" to JsonPrimitive(1),
                    "added" to JsonPrimitive(added),
                    "removed" to JsonPrimitive(removed),
                    "diff" to JsonPrimitive(diff)
                ))
            ))

            FileLogger.v(TAG, "write_file 成功 path=$path created=${!existed} lines=${content.lines().size} (+$added -$removed)")
            ToolResult.Success(
                JsonObject(mapOf(
                    "path" to JsonPrimitive(access.toDisplayPath(path)),
                    "created" to JsonPrimitive(!existed),
                    "bytes_written" to JsonPrimitive(content.length),
                    "lines_written" to JsonPrimitive(content.lines().size),
                    "added_lines" to JsonPrimitive(added),
                    "removed_lines" to JsonPrimitive(removed),
                    "hunks" to hunksJson
                ))
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "write_file 异常", e)
            ToolResult.Error(e.message ?: "写入文件失败", "WRITE_ERROR")
        }
    }

    /**
     * 构造 write_file 的统一差异文本（每行以 `+`/`-`/` ` 起头）：
     * - 新建文件：旧内容视为空，整篇按「全部新增」呈现，不跑 LCS；
     * - 覆盖写且规模可控：计算旧→新的行级 LCS 差异；
     * - 覆盖写但任一侧行数超过 [MAX_DIFF_LINES]：跳过 O(n·m) 的 LCS（移动端易 OOM），
     *   退化为整篇「全部新增」，仅展示落盘后的内容。
     */
    private fun buildWriteDiff(existed: Boolean, oldContent: String, newContent: String): String {
        val newLines = newContent.split("\n")
        if (!existed) return newLines.joinToString("\n") { "+$it" }
        val oldLines = oldContent.split("\n")
        if (maxOf(oldLines.size, newLines.size) > MAX_DIFF_LINES) {
            FileLogger.w(TAG, "write_file 文件过大跳过 LCS 差异 (old=${oldLines.size}, new=${newLines.size})")
            return newLines.joinToString("\n") { "+$it" }
        }
        return LineDiff.toUnified(oldContent, newContent)
    }

    private companion object {
        /** 旧/新任一侧行数超过此值即跳过 LCS：DP 表为 O(n·m) ints，过大会拖垮移动端内存。 */
        const val MAX_DIFF_LINES = 2000

        /** 为算差异而读取旧内容的大小上限；超过就跳过读取，差异退化为「整体新增」。 */
        const val MAX_DIFF_SOURCE_BYTES = 4L * 1024 * 1024
    }
}
