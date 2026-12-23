package com.aharou.feature.agent.domain.tool.editor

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
import com.aharou.feature.agent.domain.tool.ToolPermissionHunk
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.FileVersionRegistry
import com.aharou.feature.agent.domain.tool.STALE_FILE_CODE
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.WorkspaceFileLock
import com.aharou.feature.agent.domain.tool.file.FILE_TOOL_TIMEOUT_MS
import com.aharou.feature.agent.domain.tool.staleFileMessage
import com.aharou.feature.agent.domain.tool.file.MAX_FILE_TOOL_BYTES
import com.aharou.feature.agent.domain.tool.file.runFileOpWithTimeout
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LineDiff
import com.aharou.feature.settings.data.repository.ExecutionMode
import com.aharou.feature.settings.data.repository.ExecutionModeHolder
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.PathHomeResolver
import com.aharou.feature.workspace.domain.sha256Fingerprint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

private const val TAG = "EditFileTool"

/**
 * 基于「精确字符串匹配」的文件编辑工具，取代旧的按行号 insert/replace/delete 三件套。
 *
 * 选择字符串匹配而非行号的原因：连续编辑时，第一次修改会让后续所有行号发生漂移，
 * 行号方案因此天然脆弱。字符串匹配只依赖内容本身，且一个工具即可覆盖三种语义：
 *   - 替换：old_string -> new_string
 *   - 删除：new_string 传空串
 *   - 插入：把某段替换为「它自身 + 新内容」
 *
 * 一次调用可对同一个文件进行多处编辑：传入 edits 数组，按数组顺序依次应用，
 * 每个编辑都在前一个编辑的结果之上匹配。整批编辑是「全有或全无」的——只要有任何
 * 一个编辑匹配失败（找不到或匹配多处而未开 replace_all），整次调用都不写盘并报错，
 * 文件不会处于改了一半的状态。
 *
 * 为保证安全，默认要求每个 old_string 在当前内容中唯一；若有多处匹配，需提供更长的
 * 上下文，或对该编辑显式设置 replace_all=true 才会全部替换。
 *
 * ### 并发保护
 *
 * 本工具是典型的「读-改-写」，因此在两个层次上防护：
 *
 * 1. **路径互斥锁** [WorkspaceFileLock]：同一逻辑文件在同一时刻只有一个会话在改。
 * 2. **写前版本校验** [FileVersionRegistry]：比对模型上次读到的内容指纹与磁盘当前指纹，
 *    不一致就拒绝并提示重新读取。锁拦不住「读发生在很久以前」的过期写，这一步才能拦住。
 *
 * 校验在**锁内**执行，且以锁内重读到的内容为准（而非锁外那次读），否则"校验通过 → 拿到锁"
 * 之间仍存在被插入的窗口。
 */
class EditFileTool @Inject constructor(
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
    override val name = "editFile"
    override val description =
        "按精确字符串匹配局部修改已有文件，是修改文件的首选。edits 可一次提交多处修改，整批原子生效（任一处失败则全部回滚）。整文件重写用 writeFile。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.WRITE_WORKSPACE)

    /** edits 数组单个元素的结构，供 function-calling 的 items schema。 */
    private val editItemSchema: Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "old_string" to mapOf(
                "type" to "string",
                "description" to "要被替换的原文，需与文件当前内容逐字匹配（含缩进）。换行差异不影响匹配：文件是 CRLF 时也可以按 LF 书写。带足够上下文以保证唯一。"
            ),
            "new_string" to mapOf(
                "type" to "string",
                "description" to "替换后的新内容。传空字符串表示删除匹配到的内容。"
            ),
            "replace_all" to mapOf(
                "type" to "boolean",
                "description" to "是否替换该 old_string 的全部匹配项。默认 false（要求唯一匹配）。"
            )
        ),
        "required" to listOf("old_string", "new_string")
    )

    override val parameters = mapOf(
        "path" to ToolParameter("path", ParameterType.STRING, "文件路径：~/workspace/... 为项目文件；其它绝对路径（如 /etc/...、/root/...）为容器系统文件。", required = true),
        "edits" to ToolParameter(
            "edits",
            ParameterType.ARRAY,
            "要应用的编辑列表，按顺序依次生效，每个编辑在前一个的结果上匹配。" +
                "单处修改也用只含一个元素的数组。每个元素：{old_string, new_string, replace_all?}。",
            required = false,
            itemsSchema = editItemSchema
        ),
        "patch" to ToolParameter(
            "patch", ParameterType.STRING,
            "与 edits 二选一。单文件整行补丁，每段以 @@ 独占一行，原文行前加 -，新行前加 +，上下文行前加空格。每段原文需唯一，不写行号。",
            required = false
        )
    )

    /** 解析后的单个编辑。 */
    internal data class Edit(val oldString: String, val newString: String, val replaceAll: Boolean, val wholeLines: Boolean = false)

    /** 单个编辑应用后的差异，用于 UI 渲染与喂回模型。 */
    internal data class Hunk(val startLine: Int, val added: Int, val removed: Int, val diff: String)

    /** 顺序应用一批编辑的结果：成功携带新内容与 hunks，失败携带错误码与提示。 */
    internal sealed interface EditApplication {
        data class Success(val content: String, val hunks: List<Hunk>, val replacements: Int) : EditApplication
        data class Failure(val code: String, val message: String) : EditApplication
    }

    /**
     * 在内存的 [content] 上顺序应用 [edits]（纯函数，不碰磁盘）：任一编辑匹配失败即整体失败
     * （找不到 / 多处匹配且未开 replace_all），与执行路径全有或全无的语义一致。
     */
    internal fun applyEdits(content: String, edits: List<Edit>): EditApplication {
        var current = content
        val hunks = ArrayList<Hunk>(edits.size)
        var totalReplacements = 0
        edits.forEachIndexed { i, e ->
            // readFile 输出的换行已归一为 LF，而磁盘原文可能是 CRLF：匹配只兼容换行差异，其余逐字相等。
            val matches = findLineEndingTolerant(current, e.oldString.replace("\r\n", "\n"), e.wholeLines)
            val occurrences = matches.size
            if (occurrences == 0) {
                return EditApplication.Failure(
                    "NO_MATCH",
                    "第 ${i + 1} 个编辑未在文件中找到 old_string，请确认内容（含缩进）与当前文件完全一致；换行差异（LF/CRLF）已自动兼容" +
                        editLineHint(current, e.oldString)
                )
            }
            if (occurrences > 1 && !e.replaceAll) {
                return EditApplication.Failure(
                    "MULTIPLE_MATCHES",
                    "第 ${i + 1} 个编辑的 old_string 在文件中匹配到 $occurrences 处，请提供更长的唯一上下文" +
                        editMatchLines(current, matches)
                )
            }

            // 变更在「应用本编辑前」内容中的起始行号（1 基）。内容已包含此前所有编辑的结果，
            // 这个行号已经反映了前序编辑造成的行漂移，对自上而下的常规编辑顺序是准确的。
            val startLine = current.substring(0, matches.first().first).count { it == '\n' } + 1

            val diff = LineDiff.toUnified(e.oldString, e.newString)
            val added = diff.lines().count { it.startsWith("+") }
            val removed = diff.lines().count { it.startsWith("-") }
            hunks.add(Hunk(startLine = startLine, added = added, removed = removed, diff = diff))

            val fileLineEnding = firstLineEnding(current) ?: "\n"
            val normalizedNew = e.newString.replace("\r\n", "\n")
            val targets = if (e.replaceAll) matches else listOf(matches.first())
            val sb = StringBuilder(current.length)
            var cursor = 0
            for ((start, endExclusive) in targets) {
                sb.append(current, cursor, start)
                // 替换文本沿用匹配区域首个换行的格式，匹配区域无换行时沿用文件格式；
                // 匹配之外的区域按原样拼接，绝不被整体改写换行。
                val lineEnding = firstLineEnding(current, start, endExclusive) ?: fileLineEnding
                sb.append(normalizedNew.replace("\n", lineEnding))
                cursor = if (e.wholeLines && e.newString.isEmpty() && endExclusive < current.length) {
                    endExclusive + if (current[endExclusive] == '\r') 2 else 1
                } else endExclusive
            }
            sb.append(current, cursor, current.length)
            current = sb.toString()
            totalReplacements += if (e.replaceAll) occurrences else 1
        }
        return EditApplication.Success(current, hunks, totalReplacements)
    }

    /**
     * 授权预览：读文件 → 内存里应用 edits → 产出与执行结果同构的 hunks（不写盘）。
     * 读不到/超时/编辑预览失败一律返回 null，由调用方回退 [buildPermissionRequest]。
     */
    override suspend fun buildPermissionPreview(
        callId: String,
        args: Map<String, JsonElement>,
        context: AgentContext
    ): PendingToolPermission? {
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: return null
        val edits = parseEdits(args) ?: return null
        if (edits.any { it.oldString.isEmpty() || it.oldString == it.newString }) return null
        val access = fileAccess.forWorkspace(context.projectRoot)
        val content = try {
            runFileOpWithTimeout { if (!access.exists(path)) null else access.readFile(path) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        val applied = applyEdits(content, edits) as? EditApplication.Success ?: return null
        val previewHunks = applied.hunks.map { ToolPermissionHunk(it.startLine, it.added, it.removed, it.diff) }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认修改文件",
            summary = "AI 请求修改 ${access.toDisplayPath(path)}",
            details = "编辑数量：${edits.size}\n工具会先完整匹配，任一编辑失败则不会写入。",
            argsPreview = JsonObject(args).toString().take(500),
            previewHunks = previewHunks,
            itemKind = "edit"
        )
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val path = args["path"]?.jsonPrimitive?.contentOrNull ?: "未知文件"
        val editCount = parseEdits(args)?.size ?: 0
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认修改文件",
            summary = "AI 请求修改 $path",
            details = "编辑数量：$editCount\n工具会先完整匹配，任一编辑失败则不会写入。",
            argsPreview = argsPreview
        )
    }

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        // 会话绑定的工作区：本会话的文件操作只落在自己的工作区，不跟着全局切换走
        val access = fileAccess.forWorkspace(context.projectRoot)
        val path = args["path"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("路径参数缺失", "MISSING_PATH")
        readOnlyMountDenial(path, context.projectRoot)?.let { return it }
        return withEditGuards(access, path, context.sessionId) {
            // 实时查租约：同 writeFile，grant 要能在本轮内生效。
            performEdit(
                access, path, args,
                writeLease.pathsFor(context.sessionId) ?: context.writePaths,
                context.sessionId, context.projectRoot
            )
        }
    }

    /**
     * 只读挂载判定：同 writeFile。命中只读绑定就拒绝，判定自身失败一律放行。
     */
    private fun readOnlyMountDenial(path: String, projectRoot: String): ToolResult.Error? {
        // 只读挂载是本地 proot 的概念：远程 SSH 下路径在服务器上，和本地绑定无关。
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
     *
     * 之所以要有**锁外预检 + 锁内复检**两次校验：锁外那次负责给出不带锁的快速失败（绝大多数冲突
     * 在这里就被挡住，不必排队等锁）；锁内那次才是权威判定，因为"预检通过"与"真正拿到锁"之间
     * 可能已被其他会话写入。
     */
    private suspend fun withEditGuards(
        access: FileAccessProvider,
        path: String,
        sessionId: String?,
        block: suspend () -> ToolResult
    ): ToolResult {
        val key = access.toDisplayPath(path)
        checkVersion(access, path, key, sessionId)?.let { return it }

        return fileLock.withLock(key) {
            checkVersion(access, path, key, sessionId)?.let { return@withLock it }
            block()
        }
    }

    /**
     * 版本比对。返回 null 表示可以继续，返回 Error 表示内容已过期、拒绝写入。
     *
     * [path] 用于访问文件，[key] 用于查登记表——两者必须分开传：key 是给用户看的逻辑路径
     * （`~/workspace/...`）。
     *
     * **fail-open**：拿不到当前指纹时（远端文件超上限、IO 瞬时失败）放行并记日志。版本校验是
     * **辅助保护**，它自己的失败绝不能阻塞正常编辑——宁可漏判一次过期写，也不能因为算不出指纹就
     * 让用户改不了文件。
     */
    private suspend fun checkVersion(
        access: FileAccessProvider,
        path: String,
        key: String,
        sessionId: String?
    ): ToolResult? {
        val recorded = versions.get(sessionId, key) ?: return null
        val current = runCatching { runFileOpWithTimeout { access.fingerprint(path) } }
            .onFailure { FileLogger.w(TAG, "edit_file 无法计算当前指纹，跳过版本校验: $key", it) }
            .getOrNull() ?: return null
        if (recorded == current) return null
        FileLogger.w(TAG, "edit_file 拒绝过期写: $key（记录版本与当前不一致）")
        // 带上冲突来源：模型不用把整文件重读一遍才知道是谁改的、改完多少行。
        val writer = versions.lastWriter(key)
        val currentLines = runCatching { runFileOpWithTimeout { access.readLines(path).count() } }.getOrNull()
        return ToolResult.Error(staleFileMessage(key, writer, currentLines), STALE_FILE_CODE)
    }

    /** 复用写后登记的读盘。若期间有外部修改，不能把对方的内容记为本次写入。 */
    private suspend fun recordVersion(
        access: FileAccessProvider,
        path: String,
        key: String,
        sessionId: String?,
        content: String
    ): String = runCatching {
        runFileOpWithTimeout {
            val actual = access.fingerprint(path) ?: return@runFileOpWithTimeout "unavailable"
            if (actual != sha256Fingerprint(content.toByteArray(Charsets.UTF_8))) {
                return@runFileOpWithTimeout "mismatch"
            }
            versions.record(sessionId, key, actual)
            versions.recordWriter(key, sessionId?.takeIf { it.isNotBlank() } ?: "未知会话")
            "verified"
        } ?: "unavailable"
    }.onFailure { FileLogger.w(TAG, "edit_file 写后登记版本失败: $key", it) }.getOrDefault("unavailable")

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

    /** 在同一文件锁内完成读写和版本登记。 */
    private suspend fun performEdit(
        access: FileAccessProvider,
        path: String,
        args: Map<String, JsonElement>,
        writePaths: Set<String>?,
        sessionId: String?,
        workspaceRoot: String?
    ): ToolResult {
        return try {
            WriteLease.denialReason(writePaths, path, sessionId, workspaceRoot)?.let { reason ->
                FileLogger.w(TAG, "edit_file 被写路径租约拒绝: $path ($reason)")
                notifyLeaseDenied(sessionId, path, reason)
                return ToolResult.Error("${WriteLease.DENIAL_PREFIX}：$reason", "WRITE_LEASE_DENIED")
            }

            val edits = parseEdits(args)
                ?: return ToolResult.Error("请提供有效的 patch 或非空 edits，不能同时传入。每项必须显式提供 old_string 和 new_string。", "MISSING_EDITS")

            // 逐个校验编辑本身的合法性（空 old_string / 无变化），避免无意义改动。
            edits.forEachIndexed { i, e ->
                if (e.oldString.isEmpty()) {
                    return ToolResult.Error("第 ${i + 1} 个编辑的 old_string 不能为空；创建文件请用 writeFile。", "EMPTY_OLD_STRING")
                }
                if (e.oldString == e.newString) {
                    return ToolResult.Error("第 ${i + 1} 个编辑的 old_string 与 new_string 相同，无需修改", "NO_OP")
                }
            }

            FileLogger.d(TAG, "edit_file path=$path (edits=${edits.size})")
            if (!access.exists(path)) {
                FileLogger.w(TAG, "edit_file 文件不存在: $path")
                return ToolResult.Error("文件不存在: $path", "FILE_NOT_FOUND")
            }
            val fileSize = runCatching { access.fileSize(path) }.getOrDefault(0L)
            if (fileSize > MAX_FILE_TOOL_BYTES) {
                FileLogger.w(TAG, "edit_file 文件过大: $path ($fileSize 字节)")
                return ToolResult.Error(
                    "文件 $fileSize 字节，超过 editFile 的 ${MAX_FILE_TOOL_BYTES / 1024 / 1024}MB 上限" +
                        "（精确匹配需整篇载入内存，超大文件会拖垓设备）。请改用 Bash 里的 sed 等工具处理。",
                    "FILE_TOO_LARGE"
                )
            }

            // 先在内存里顺序应用所有编辑；任一失败立刻返回、绝不写盘（全有或全无）。
            val original = runFileOpWithTimeout { access.readFile(path) }
                ?: return ToolResult.Error(
                    "读取文件超时（超过 ${FILE_TOOL_TIMEOUT_MS / 1000} 秒仍未返回）：$path",
                    "TIMEOUT"
                )
            val applied = when (val result = applyEdits(original, edits)) {
                is EditApplication.Success -> result
                is EditApplication.Failure -> {
                    FileLogger.w(TAG, "edit_file 编辑应用失败(${result.code}): $path")
                    return ToolResult.Error(result.message, result.code)
                }
            }
            val content = applied.content
            val hunks = applied.hunks
            val totalReplacements = applied.replacements

            val writeFinished = runFileOpWithTimeout { access.writeFile(path, content, overwrite = true) }
            if (writeFinished == null) {
                FileLogger.w(TAG, "edit_file 写入超时（>${FILE_TOOL_TIMEOUT_MS}ms）: $path")
                return ToolResult.Error(
                    "写入文件超时（超过 ${FILE_TOOL_TIMEOUT_MS / 1000} 秒仍未返回）：$path",
                    "TIMEOUT"
                )
            }

            val verification = recordVersion(access, path, access.toDisplayPath(path), sessionId, content)
            val addedTotal = hunks.sumOf { it.added }
            val removedTotal = hunks.sumOf { it.removed }
            val hunksJson = JsonArray(hunks.map { h ->
                JsonObject(mapOf(
                    "start_line" to JsonPrimitive(h.startLine),
                    "added" to JsonPrimitive(h.added),
                    "removed" to JsonPrimitive(h.removed),
                    "diff" to JsonPrimitive(h.diff)
                ))
            })

            FileLogger.v(TAG, "edit_file 成功 path=$path edits=${edits.size} replacements=$totalReplacements")
            if (SharedInbox.isInboxPath(path)) inboxEvents.notifyChanged()
            ToolResult.Success(
                JsonObject(mapOf(
                    "status" to JsonPrimitive("edited"),
                    "write_verification" to JsonPrimitive(verification),
                    "path" to JsonPrimitive(access.toDisplayPath(path)),
                    "edits_count" to JsonPrimitive(edits.size),
                    "replacements" to JsonPrimitive(totalReplacements),
                    "total_lines" to JsonPrimitive(content.lines().size),
                    "added_lines" to JsonPrimitive(addedTotal),
                    "removed_lines" to JsonPrimitive(removedTotal),
                    "hunks" to hunksJson
                ))
            )
        } catch (e: Exception) {
            FileLogger.e(TAG, "edit_file 异常", e)
            ToolResult.Error(e.message ?: "编辑文件失败", "EDIT_ERROR")
        }
    }

    /**
     * 在 [content] 中查找 [pattern]（字面文本，换行需先归一为 LF）的全部出现位置，容忍换行差异：
     * pattern 里的 \n 可匹配 content 的 \r\n 或单个 \n，其余字符逐字相等。返回非重叠的
     * [start, endExclusive) 区间，按出现顺序排列。
     *
     * 特意不用正则实现：把多行 old_string 拼成单条正则时，正则引擎的匹配递归深度随行数增长，
     * 模型整段替换上千行会抛 StackOverflowError——它是 Error，catch(Exception) 拦不住，
     * 会穿透协程作用域直接崩进程。逐字符迭代扫描没有栈深问题。
     */
    private fun findLineEndingTolerant(content: String, pattern: String, wholeLines: Boolean): List<Pair<Int, Int>> {
        val matches = ArrayList<Pair<Int, Int>>()
        val n = content.length
        val m = pattern.length
        // 每个模式字符至少消耗一个内容字符，起点超过 n-m 不可能完整匹配。
        if (m == 0 || m > n) return matches
        var i = 0
        outer@ while (i <= n - m) {
            if (wholeLines && i > 0 && content[i - 1] != '\n') {
                i++
                continue
            }
            var ci = i
            var pj = 0
            while (pj < m) {
                val pc = pattern[pj]
                if (pc == '\n') {
                    if (ci + 1 < n && content[ci] == '\r' && content[ci + 1] == '\n') {
                        ci += 2
                    } else if (ci < n && content[ci] == '\n') {
                        ci += 1
                    } else {
                        i++
                        continue@outer
                    }
                } else if (ci < n && content[ci] == pc) {
                    ci += 1
                } else {
                    i++
                    continue@outer
                }
                pj++
            }
            if (wholeLines && ci < n && content[ci] != '\n' && !content.startsWith("\r\n", ci)) {
                i++
                continue
            }
            matches.add(i to ci)
            i = if (wholeLines) i + 1 else ci
        }
        return matches
    }

    /**
     * [text] 的 [fromIndex, toIndex) 区间内首个换行的形态（"\r\n" 或 "\n"），无换行返回 null。
     * 判断 \r 是否成对只在区间内进行：能进入匹配区间的 \n，其配对 \r（若有）必在区间内。
     */
    private fun firstLineEnding(text: String, fromIndex: Int = 0, toIndex: Int = text.length): String? {
        for (k in fromIndex until toIndex) {
            if (text[k] == '\n') return if (k > fromIndex && text[k - 1] == '\r') "\r\n" else "\n"
        }
        return null
    }

    override fun argumentError(args: Map<String, JsonElement>): String? {
        val edits = parseEdits(args) ?: return "editFile: patch XOR edits[{old_string,new_string}]"
        val bad = edits.indexOfFirst { it.oldString.isEmpty() || it.oldString == it.newString }
        return if (bad < 0) null else "edits[$bad]: empty old_string / no change"
    }

    private fun parseEdits(args: Map<String, JsonElement>) = parseFileEdits(args)

}
