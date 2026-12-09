package com.aharou.feature.agent.domain.container

import android.content.Context
import com.aharou.core.util.FileLogger
import com.aharou.core.util.writeTextSafely
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.agent.domain.tool.device.ClipboardHandler
import com.aharou.feature.agent.domain.tool.device.NotificationHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 容器内 CLI 调宿主能力的文件信箱（宿主侧）。
 *
 * 容器里没有 adb / 没有 root，剪贴板与通知这类宿主能力只能靠 app 代办。走的是与
 * [com.aharou.feature.credentials.data.CredentialRequestBridge] 同一套「绑定目录里投文件」的做法：
 * 容器内 `/root/.aharou/cli`（经 `-b` 绑定即宿主 `filesDir/aharou/cli`，同一 inode）——
 *  - 请求：`cli-req-<id>`（KV 行）+ `cli-req-<id>.payload`（要写入的原文，避免 KV 里塞多行文本还得转义）；
 *  - 响应：`cli-resp-<id>`（KV 行，`status=ok|error`、`code=`、`message=`）+ `cli-resp-<id>.payload`（读回的内容）。
 *
 * 为什么整份文本单独放 payload 文件：guest 侧是 shell 脚本，`printf '%s' "$text" > payload` 就写完了，
 * 不用关心转义、换行或 base64；KV 文件里也就不会出现半截文本，解析不会因为文本内容而失败。
 *
 * guest 侧的写入顺序：**先写 payload，再把请求文件写出来**——请求文件出现就等于「可以处理了」，
 * 宿主不会再猜 payload 是不是还没写完。
 *
 * 超时：宿主处理单个请求超过 [HANDLE_TIMEOUT_MS] 就照样写一条 `code=CLI_TIMEOUT` 的响应，
 * 而不是让 guest 无限等——guest 侧也应自带等待上限，两边都超时才算真的没人处理。
 *
 * 生命周期：`@Singleton`，由 App 启动时调 [start]（与凭据桥同位置），见 AIEditorApp。
 * 没接线时本类完全惰性，不占线程也不建目录。
 */
@Singleton
class ContainerCliBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val clipboard: ClipboardHandler,
    private val notification: NotificationHandler
) {
    private companion object {
        const val TAG = "ContainerCliBridge"
        const val REQ_PREFIX = "cli-req-"
        const val RESP_PREFIX = "cli-resp-"
        const val PAYLOAD_SUFFIX = ".payload"

        /** 轮询间隔：剪贴板/通知都是即时操作，500ms 已经远快于人类感知，也不值得用 inotify。 */
        const val POLL_MS = 500L

        /** 单个请求的宿主处理上限；超时写明确错误，不让 guest 干等。 */
        const val HANDLE_TIMEOUT_MS = 15_000L

        /** 超过这个年龄的请求/响应视为残留（App 被杀时 guest 早已放弃），启动时清掉。 */
        const val STALE_MS = 10 * 60_000L

        /**
         * 刚出现的请求文件先等这么久再判「格式不对」：guest 常见写法是 `printf … > cli-req-<id>`，
         * 文件先以空文件出现再被写入，读得太早只会看到一个空文件。
         */
        const val WRITE_GRACE_MS = 2_000L

        /** payload 上限：剪贴板文本再大也不该走文件信箱，超过就报错，别把几 MB 读进内存。 */
        const val MAX_PAYLOAD_BYTES = 1L * 1024 * 1024

        /** 请求文件上限：它只装几行 KV，超过这个量级说明文件根本就不是请求。 */
        const val MAX_REQUEST_BYTES = 64L * 1024

        const val SEEN_CAP = 64

        const val CMD_CLIPBOARD_READ = "clipboard_read"
        const val CMD_CLIPBOARD_WRITE = "clipboard_write"
        const val CMD_NOTIFICATION_SEND = "notification_send"

        val SUPPORTED = "$CMD_CLIPBOARD_READ / $CMD_CLIPBOARD_WRITE / $CMD_NOTIFICATION_SEND"
    }

    private var job: Job? = null

    /** 已处理过的请求 id，防止轮询重复处理同一条（处理完会删请求文件，这里兜住删除失败的情况）。 */
    private val seen = LinkedHashSet<String>()

    /** 启动轮询，幂等可重复调。 */
    fun start() {
        if (job != null) return
        val dir = File(context.filesDir, "aharou/cli").apply { mkdirs() }
        job = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            cleanupStale(dir)
            while (true) {
                runCatching { pollOnce(dir) }.onFailure { FileLogger.w(TAG, "CLI 桥轮询失败", it) }
                delay(POLL_MS)
            }
        }
        FileLogger.i(TAG, "容器 CLI 桥已启动，监听 ${dir.absolutePath}")
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** 扫一轮请求目录；处理是串行的，避免同一 id 的两个请求文件互相覆盖响应。 */
    private suspend fun pollOnce(dir: File) {
        // .payload 也带 cli-req- 前缀，必须排除，否则会被当成请求先处理一遍、把真实请求的 payload 删掉。
        val requests = dir.listFiles { f ->
            f.name.startsWith(REQ_PREFIX) && !f.name.endsWith(".tmp") && !f.name.endsWith(PAYLOAD_SUFFIX)
        } ?: return
        for (file in requests) {
            val id = file.name.removePrefix(REQ_PREFIX)
            if (id.isEmpty()) continue
            // 还没写完的先放过，下一轮再读；已经放了一会儿仍然没有 cmd= 才算真格式错（交给 handle 报错）。
            if (System.currentTimeMillis() - file.lastModified() < WRITE_GRACE_MS && readRequest(file) == null) continue
            if (!claim(id)) continue
            handle(dir, id, file)
        }
    }

    private fun claim(id: String): Boolean {
        synchronized(seen) {
            if (!seen.add(id)) return false
            if (seen.size > SEEN_CAP) seen.remove(seen.first())
            return true
        }
    }

    private suspend fun handle(dir: File, id: String, requestFile: File) {
        val payloadFile = File(dir, "$REQ_PREFIX$id$PAYLOAD_SUFFIX")
        val request = readRequest(requestFile)
        val outcome = when {
            request == null -> CliOutcome.failure(
                "CLI_BAD_REQUEST",
                "请求文件 ${requestFile.name} 读不到 cmd= 行（或文件超过 ${MAX_REQUEST_BYTES / 1024} KB），" +
                    "至少要写 cmd=$CMD_CLIPBOARD_READ 这类命令名"
            )
            System.currentTimeMillis() - requestFile.lastModified() > STALE_MS -> CliOutcome.failure(
                "CLI_REQUEST_EXPIRED",
                "这条请求放在目录里超过 ${STALE_MS / 60_000} 分钟才被处理，已按过期丢弃；请重新发起"
            )
            else -> withTimeoutOrNull(HANDLE_TIMEOUT_MS) {
                try {
                    execute(request, payloadFile)
                } catch (e: CancellationException) {
                    // 超时本身就是靠取消实现的，吞掉它就永远拿不到 null，也就发不出 CLI_TIMEOUT。
                    throw e
                } catch (e: Throwable) {
                    FileLogger.e(TAG, "处理 CLI 请求失败 id=$id cmd=${request.cmd}", e)
                    CliOutcome.failure("CLI_INTERNAL", "宿主处理请求时出错：${e.message ?: e.javaClass.simpleName}")
                }
            } ?: CliOutcome.failure(
                "CLI_TIMEOUT",
                "宿主处理 ${request.cmd} 超过 ${HANDLE_TIMEOUT_MS / 1000} 秒，已放弃；稍后重试，或改用 agent 的 device 工具"
            )
        }
        respond(dir, id, outcome)
        // 请求方只读响应，请求文件由这边删掉：留在目录里会在去重窗口滑出后被再处理一遍。
        deleteQuietly(requestFile)
        deleteQuietly(payloadFile)
        FileLogger.i(TAG, "CLI 请求 id=$id cmd=${request?.cmd ?: "-"} => ${if (outcome.ok) "ok" else outcome.code}")
    }

    private suspend fun execute(request: CliRequest, payloadFile: File): CliOutcome = when (request.cmd) {
        CMD_CLIPBOARD_READ -> fromToolResult(clipboard.read(), keepText = true)

        CMD_CLIPBOARD_WRITE -> {
            val text = readPayload(payloadFile)
            when {
                text == null -> payloadError(payloadFile)
                text.isEmpty() -> CliOutcome.failure("CLI_MISSING_TEXT", "clipboard_write 需要把要写入的文本放进 ${payloadFile.name}")
                else -> fromToolResult(clipboard.write(text), keepText = false)
            }
        }

        CMD_NOTIFICATION_SEND -> {
            val body = readPayload(payloadFile)
            when {
                body == null -> payloadError(payloadFile)
                body.isEmpty() && request.title.isBlank() -> CliOutcome.failure(
                    "CLI_MISSING_TEXT",
                    "notification_send 至少要有标题（请求文件里的 title=）或正文（${payloadFile.name}）"
                )
                else -> fromToolResult(
                    notification.send(request.title.ifBlank { "Aharou" }, body.orEmpty()),
                    keepText = false
                )
            }
        }

        else -> CliOutcome.failure("CLI_UNKNOWN_COMMAND", "未知命令 ${request.cmd}；支持 $SUPPORTED")
    }

    /** 请求文件按 KV 行读；只认第一条非空、非注释、含 `=` 的行组，cmd 缺失即视为格式错误。 */
    private fun readRequest(file: File): CliRequest? {
        if (!file.isFile || file.length() == 0L) return null
        if (file.length() > MAX_REQUEST_BYTES) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val fields = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        val cmd = fields["cmd"]?.takeIf { it.isNotBlank() } ?: return null
        return CliRequest(cmd = cmd, title = fields["title"].orEmpty())
    }

    /**
     * 读 payload 原文；不存在当空串，超上限返回 null（由调用方报明确错误）。
     * 不做 trim：剪贴板内容的前后空白是用户的真实内容。
     */
    private fun readPayload(file: File): String? {
        if (!file.isFile) return ""
        if (file.length() > MAX_PAYLOAD_BYTES) return null
        return runCatching { file.readText() }.getOrNull() ?: ""
    }

    private fun payloadError(file: File) = CliOutcome.failure(
        "CLI_PAYLOAD_TOO_LARGE",
        "${file.name} 超过 ${MAX_PAYLOAD_BYTES / 1024} KB，文件信箱不适合传这么大的文本"
    )

    /** 工具结果 → 响应。error 的 code 原样带出（如 NOTIFICATIONS_DISABLED），guest 侧才能给出可操作的提示。 */
    private fun fromToolResult(result: ToolResult, keepText: Boolean): CliOutcome = when (result) {
        is ToolResult.Success -> {
            val obj = result.data as? JsonObject
            CliOutcome.success(
                message = obj?.get("message")?.jsonPrimitive?.contentOrNull ?: "ok",
                payload = if (keepText) obj?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty() else null
            )
        }
        is ToolResult.Error -> CliOutcome.failure(result.code, result.message)
        is ToolResult.Partial -> CliOutcome.success(
            message = result.message,
            payload = if (keepText) (result.data as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull else null
        )
    }

    /** 原子写响应：先写 .tmp 再 rename，guest 轮询时不会读到半截文件。 */
    private fun respond(dir: File, id: String, outcome: CliOutcome) {
        val body = buildString {
            append("status=").append(if (outcome.ok) "ok" else "error").append('\n')
            outcome.code?.let { append("code=").append(it).append('\n') }
            append("message=").append(outcome.message.replace('\n', ' ').replace('\r', ' ')).append('\n')
        }
        writeAtomically(File(dir, RESP_PREFIX + id), body)
        // 空的读结果也要落文件存在：guest 侧「读到响应但没有 payload」与「payload 是空的」要能区分。
        outcome.payload?.let { writeAtomically(File(dir, "$RESP_PREFIX$id$PAYLOAD_SUFFIX"), it) }
    }

    private fun writeAtomically(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            tmp.writeTextSafely(content, TAG)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeTextSafely(content, TAG)
                tmp.delete()
            }
        }.onFailure { FileLogger.w(TAG, "写 CLI 响应失败：${target.name}", it) }
    }

    /** 启动时清残留：上次进程被杀时留下的请求/响应，guest 早就放弃了，留着只会被再处理一遍。 */
    private fun cleanupStale(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_MS
        runCatching {
            dir.listFiles()
                ?.filter { it.name.startsWith(REQ_PREFIX) || it.name.startsWith(RESP_PREFIX) }
                ?.filter { it.lastModified() < cutoff }
                ?.forEach { it.delete() }
        }.onFailure { FileLogger.w(TAG, "清理 CLI 残留文件失败", it) }
    }

    private fun deleteQuietly(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    /** guest 侧请求：cmd 必填，title 只有通知用。 */
    private data class CliRequest(val cmd: String, val title: String)

    /** 回给 guest 的结果；[payload] 为空表示这条命令没有返回内容。 */
    private data class CliOutcome(
        val ok: Boolean,
        val code: String?,
        val message: String,
        val payload: String?
    ) {
        companion object {
            fun success(message: String, payload: String?) = CliOutcome(true, null, message, payload)
            fun failure(code: String, message: String) = CliOutcome(false, code, message.ifBlank { code }, null)
        }
    }
}
