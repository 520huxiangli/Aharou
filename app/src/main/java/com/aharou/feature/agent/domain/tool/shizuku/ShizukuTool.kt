package com.aharou.feature.agent.domain.tool.shizuku

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.container.BoundedOutput
import com.aharou.feature.agent.domain.shell.HostShellManager
import com.aharou.feature.agent.domain.shell.HostShellMode
import com.aharou.feature.agent.domain.shizuku.ShizukuState
import com.aharou.feature.agent.domain.tool.AgentTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.PendingToolPermission
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolPermissionPolicy
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * 在宿主 Android 系统上执行命令的工具：有 root 走 root（uid 0），否则走 Shizuku（adb shell，uid 2000）。
 *
 * 与 [com.aharou.feature.agent.domain.tool.container.ExecuteCommandTool]（本地容器 / 远程 SSH）不同，
 * 本工具直接作用于 Android 系统本身：可执行 `pm` / `am` / `cmd` 等系统命令、读写 `/sdcard` 等。
 * 需用户已授予本应用 root 权限，或安装并授权 Shizuku，否则返回错误提示。
 *
 * 执行是同步、一次性的（无逐行回传），故不实现流式输出。
 */
class ShizukuTool @Inject constructor(
    private val hostShell: HostShellManager
) : AgentTool() {
    private companion object {
        const val TAG = "ShizukuTool"

        const val DEFAULT_TIMEOUT_SECONDS = 120L
        const val MAX_TIMEOUT_SECONDS = 1_800L
    }

    override val name = "Shizuku"

    override val description =
        "在宿主 Android 系统上执行命令（有 root 时为 uid 0，否则等价 `adb shell`）：" +
            "`pm`/`am`/`cmd` 等系统操作、读写 /sdcard，以及**系统任意路径**——有 root 时含 " +
            "`/data/data/<包名>` 这类应用私有目录。" +
            "注意 `readFile`/`writeFile` 只允许工作区、容器 rootfs、AI 配置、记忆与共享区，" +
            "要读写别处的路径就用本工具跑 shell 命令，别在文件工具上死磕。" +
            "需已授予 root 权限或安装并授权 Shizuku，且每次调用都会弹窗确认。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "要通过 adb shell 执行的 Shell 命令",
            required = true
        ),
        "timeout" to ToolParameter(
            name = "timeout",
            type = ParameterType.INTEGER,
            description = "命令最长执行时间（秒），超时将被强制终止。默认 $DEFAULT_TIMEOUT_SECONDS 秒，上限 $MAX_TIMEOUT_SECONDS 秒。",
            required = false
        )
    )

    private fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_SECONDS
        return seconds.coerceIn(1L, MAX_TIMEOUT_SECONDS) * 1000L
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val command = args["command"]?.jsonPrimitive?.contentOrNull ?: "未知命令"
        val timeoutSeconds = resolveTimeoutMs(args) / 1000L
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认执行 Shizuku 命令",
            summary = command,
            details = "将以 root（或 adb shell）身份在 Android 系统上执行。\n超时：${timeoutSeconds} 秒",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数: command")

        if (hostShell.ensureMode() == HostShellMode.UNAVAILABLE) {
            val state = hostShell.shizukuState.value
            return ToolResult.Error(
                "宿主命令通道不可用：${stateHint(state)}；也可以给本应用授予 root 权限后重试",
                code = "SHIZUKU_NOT_READY",
                // 只有「服务没开」这一种值得原样重试；没装、没授权都得用户先动一下。
                retryable = state == ShizukuState.NOT_RUNNING
            )
        }

        return try {
            val timeoutMs = resolveTimeoutMs(args)
            FileLogger.d(TAG, "Shizuku exec (timeout=${timeoutMs}ms): $command")
            val result = hostShell.run(command, timeoutMs)
            val bounded = BoundedOutput().apply { append(result.output) }
            val output = bounded.build()
            FileLogger.v(
                TAG,
                "Shizuku exec 完成（${channelName(result.backend)}），输出 ${result.output.length} 字符，退出码 ${result.exitCode}"
            )
            // 通道与 uid 必须一起交回去：不标的话模型分不清「pm list packages 能用」而
            // 「dumpsys battery 不行」是权限差异还是工具本身坏了，然后会报告一个 App
            // 实际没有的能力。exitCode 过去也没回传，模型只能从文本猜命令成没成。
            ToolResult.Success(
                buildJsonObject {
                    put("output", output)
                    put("channel", channelName(result.backend))
                    put("uid", if (result.backend == HostShellMode.ROOT) 0 else 2000)
                    put("exitCode", result.exitCode)
                    if (bounded.truncated) put("truncated", true)
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "Shizuku exec 失败: $command", e)
            ToolResult.Error(
                "以 ${channelName(hostShell.mode.value)} 执行命令失败: ${e.message}",
                code = "EXEC_FAILED",
                // 通道已判定可用、却在这条上抛异常：多为子进程被系统回收或短暂 IO 故障。
                retryable = true
            )
        }
    }

    /** 通道名用工具链里通行的叫法，模型一看就知道权限边界在哪。 */
    private fun channelName(mode: HostShellMode): String = when (mode) {
        HostShellMode.ROOT -> "root"
        HostShellMode.SHIZUKU -> "adb"
        HostShellMode.UNAVAILABLE -> "none"
    }

    private fun stateHint(state: ShizukuState): String = when (state) {
        ShizukuState.NOT_INSTALLED -> "未安装 Shizuku，请先安装并启动 Shizuku 服务"
        ShizukuState.NOT_RUNNING -> "Shizuku 服务未运行，请在 Shizuku 应用中启动服务"
        ShizukuState.PERMISSION_DENIED -> "本应用尚未获得 Shizuku 授权，请在设置中授予"
        ShizukuState.READY -> ""
    }
}
