package com.aharou.feature.agent.domain.tool.editor

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.tool.AbstractContextualTool
import com.aharou.feature.agent.domain.tool.ParameterType
import com.aharou.feature.agent.domain.tool.ToolCapability
import com.aharou.feature.agent.domain.tool.ToolParameter
import com.aharou.feature.agent.domain.tool.ToolResult
import com.aharou.feature.editor.domain.diagnostics.DiagnosticsRunner
import com.aharou.feature.editor.domain.diagnostics.MAX_DIAGNOSTIC_FILE_BYTES
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.FileReadTooLargeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 语法检查工具：把编辑器里那套波浪线（[DiagnosticsRunner]）暴露给 AI。
 *
 * 只读：[DiagnosticsRunner] 内部只解析文本或跑固定的检查命令，
 * 不执行用户或模型提供的任意命令，因此按 [ToolCapability.READ_WORKSPACE] 免授权。
 */
class DiagnosticsTool @Inject constructor(
    private val diagnosticsRunner: DiagnosticsRunner,
    private val fileAccess: FileAccessProvider,
) : AbstractContextualTool() {

    override val name = "diagnostics"

    override val description =
        "对工作区文件跑一次语法检查，返回行号、级别与提示，等价于编辑器里的波浪线。覆盖 " +
            "Python / Lua / Shell / JavaScript / JSON。不支持返回 supported=false，超过 512 KiB 返回 skipped=true。容器或检查器不可用也可能返回空列表，不能据此判定无错。"

    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)

    override val parameters = mapOf(
        "path" to ToolParameter(
            "path",
            ParameterType.STRING,
            "要检查的文件路径：~/workspace/... 为项目文件；其它绝对路径为容器系统文件。",
            required = true
        ),
        "severity" to ToolParameter(
            "severity",
            ParameterType.STRING,
            "只返回指定级别，缺省返回全部。",
            required = false,
            enum = listOf("ERROR", "WARNING", "INFO")
        )
    )

    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: AgentContext
    ): ToolResult {
        val path = args["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (path.isEmpty()) return ToolResult.Error("路径参数缺失", "MISSING_PATH")

        val access = fileAccess.forWorkspace(context.projectRoot)
        return try {
            // 取文件元数据可能是远程 SFTP 的阻塞调用，不能放在调用方线程（工具默认跑在主线程）。
            val size = withContext(Dispatchers.IO) {
                if (access.exists(path)) access.fileSize(path) else -1L
            }
            if (size < 0L) return ToolResult.Error("文件不存在: $path", "FILE_NOT_FOUND")
            val supported = diagnosticsRunner.isSupported(path)
            if (supported && size > MAX_DIAGNOSTIC_FILE_BYTES) return tooLarge(path)
            val all = if (!supported) {
                emptyList()
            } else if (path.substringAfterLast('/').substringAfterLast('.', "").equals("json", ignoreCase = true)) {
                // 文件在 stat 后仍可增长，读取时再限一次，远程文件也不会被整份拉回。
                val bytes = withContext(Dispatchers.IO) {
                    access.readBytes(path, MAX_DIAGNOSTIC_FILE_BYTES.toLong())
                }
                withContext(Dispatchers.Default) { diagnosticsRunner.checkJsonText(bytes.decodeToString()) }
            } else {
                diagnosticsRunner.check(path, size.toInt(), context.projectRoot)
            }
            val only = args["severity"]?.jsonPrimitive?.contentOrNull?.uppercase()
            val kept = if (only.isNullOrEmpty()) all else all.filter { it.severity.name == only }

            ToolResult.Success(
                buildJsonObject {
                    put("file", JsonPrimitive(path))
                    put("supported", JsonPrimitive(supported))
                    if (!supported) {
                        put("note", JsonPrimitive("当前文件类型暂不支持内置语法检查，diagnostics 为空不代表无语法错误。"))
                    }
                    put("count", JsonPrimitive(kept.size))
                    put("diagnostics", buildJsonArray {
                        kept.forEach { d ->
                            add(
                                buildJsonObject {
                                    put("line", JsonPrimitive(d.line))
                                    put("column", JsonPrimitive(d.column))
                                    put("end_column", JsonPrimitive(d.endColumn))
                                    put("severity", JsonPrimitive(d.severity.name))
                                    put("message", JsonPrimitive(d.message))
                                }
                            )
                        }
                    })
                }
            )
        } catch (_: FileReadTooLargeException) {
            tooLarge(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w(TAG, "diagnostics 执行失败: $path", e)
            ToolResult.Error(e.message ?: "语法检查失败", "DIAGNOSTICS_FAILED")
        }
    }

    private fun tooLarge(path: String) = ToolResult.Success(buildJsonObject {
        put("file", JsonPrimitive(path))
        put("supported", JsonPrimitive(true))
        put("skipped", JsonPrimitive(true))
        put("reason", JsonPrimitive("FILE_TOO_LARGE"))
        put("max_bytes", JsonPrimitive(MAX_DIAGNOSTIC_FILE_BYTES))
        put("note", JsonPrimitive("文件超过诊断大小上限，未检查，不能据此判定语法正确。"))
        put("count", JsonPrimitive(0))
        put("diagnostics", buildJsonArray {})
    })

    private companion object {
        const val TAG = "DiagnosticsTool"
    }
}
