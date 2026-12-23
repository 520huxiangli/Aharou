package com.aharou.feature.agent.domain.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.presentation.MessageRole
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 子代理收尾的统一检查：结论文本、claim 裁定、终止判定与 token 用量一次算好。
 *
 * 此前「子代理说完成」就等于完成——终态只有主代理主动 `task(action="read")` 才看得到，
 * 不读就发现不了虚报。这里把 [SubAgentClaimVerifier] 与 [SubAgentConclusionJudge] 的判定
 * 编排到一处，供会话收尾（`AgentTurnRunner`）与 `task` 读取路径共用，避免两边各写一份而逐渐分叉。
 *
 * 只做编排与证据收集，判定/核验一律走上面两个组件，不在本文件里另立一套规则。
 */
object SubAgentResultInspector {

    private const val TAG = "SubAgentResultInspector"

    /** 复用同一份 Json 实例：每次新建都要重初始化格式配置，编译器也会提示。 */
    private val jsonCodec = Json { ignoreUnknownKeys = true }

    /** 结论摘要上限：够父代理判断要不要深读，又不至于把整篇结论塞进通知。 */
    private const val CONCLUSION_EXCERPT_MAX = 800

    /** 改动文件最多逐个列出几条，超出只报总数——绝对路径很占上下文。 */
    private const val CHANGED_FILES_LISTED_MAX = 8

    private const val CONCLUSION_LABEL = "结论摘要："
    private const val CHANGED_FILES_LABEL = "改动文件："

    /** 一次收尾检查的结果。 */
    data class Result(
        /** 结论文本，已剥离 claim 协议块——原始 JSON 不进父上下文。 */
        val conclusion: String,
        /** claim 核验报告；子代理未声明 claim 时为 null。 */
        val report: SubAgentClaimVerifier.Report?,
        /** 终止判定。 */
        val verdict: SubAgentVerdict,
        /** 子会话累计输入 token（按 ASSISTANT 行汇总）。 */
        val inputTokens: Int,
        /** 子会话累计输出 token（按 ASSISTANT 行汇总）。 */
        val outputTokens: Int,
        /** 成功落盘的目标文件（去重、按调用顺序）：让父代理看通知就知道改了什么，不必再补一次 task(read)。 */
        val changedFiles: List<String> = emptyList(),
    ) {
        /** 是否因 claim 验收项核验不上而降级。 */
        val downgraded: Boolean get() = report?.downgraded == true

        fun withRuntime(blocker: SubAgentVerdict?): Result {
            if (blocker == null || (blocker.termination == SubAgentTermination.UNVERIFIED && !verdict.accepted)) return this
            if (blocker.termination == SubAgentTermination.RUNNING) {
                return copy(verdict = blocker, report = null, conclusion = "", changedFiles = emptyList())
            }
            val effective = if (blocker.termination == SubAgentTermination.RUN_FAILED) "failed" else "partial"
            val adjusted = report?.let {
                if (it.effectiveStatus == "failed" || it.effectiveStatus == effective) it
                else it.copy(effectiveStatus = effective, downgraded = true)
            }
            return copy(verdict = blocker, report = adjusted)
        }

        /** 收尾事件 detail 用的概要：终态、原因、claim 裁定、token 用量，外加结论摘要与改动文件。 */
        fun renderDetail(): String = buildString {
            append("终止状态：").append(verdict.termination.name)
            if (verdict.reason.isNotBlank()) append("（").append(verdict.reason).append("）")
            append("\n交付判定：").append(if (verdict.accepted) "已交付" else "未交付")
            report?.let { append("\n").append(SubAgentClaimVerifier.renderAdjudication(it)) }
            append("\ntoken 用量：输入 ").append(inputTokens).append(" / 输出 ").append(outputTokens)
            // 父代理只看通知就要决定「还要不要再 task(read)」：结论与改动文件直接带上，省掉那一趟往返。
            if (conclusion.isNotBlank()) {
                append("\n").append(CONCLUSION_LABEL).append(excerpt(conclusion))
            }
            if (changedFiles.isNotEmpty()) {
                append("\n").append(CHANGED_FILES_LABEL).append(renderFileList(changedFiles))
            }
        }
    }

    /**
     * 检查一个子会话的收尾状态。
     *
     * @param sessionId 子会话 id，仅用于非交付时的诊断日志。
     * @param messages 子会话消息（[AgentMessageEntity] 列表），由调用方按会话读取后传入。
     */
    suspend fun inspect(sessionId: String, messages: List<AgentMessageEntity>): Result {
        // 重新派发后，前一轮的回复和写入不能证明本轮已交付；用量仍按整段会话累计。
        val turn = messages.drop(messages.indexOfLast { it.role == MessageRole.USER.name } + 1)
        val lastAssistant = turn.lastOrNull { it.role == MessageRole.ASSISTANT.name || it.role == MessageRole.TOOL.name }
            ?.takeIf { it.role == MessageRole.ASSISTANT.name && it.content.isNotBlank() &&
                (it.toolCallsJson.isNullOrBlank() || it.toolCallsJson?.trim() == "[]") }
        val text = lastAssistant?.content.orEmpty()
        val claim = runCatching { SubAgentClaimVerifier.parse(text) }.getOrNull()
        val conclusion = if (claim == null) text else SubAgentClaimVerifier.stripClaimBlock(text)
        val evidence = collectEvidence(turn)
        val report = claim?.let { SubAgentClaimVerifier.verify(it, evidence) }
        val judged = SubAgentConclusionJudge.judge(
            conclusion = conclusion,
            evidence = collectConclusionEvidence(turn),
            claimDowngraded = report?.downgraded == true,
        )
        val verdict = if (judged.accepted && report != null && report.effectiveStatus != "complete") {
            SubAgentVerdict(SubAgentTermination.INCOMPLETE_SELF_REPORTED, false, "交付声明为 ${report.effectiveStatus}")
        } else judged
        if (!verdict.accepted) {
            FileLogger.w(
                TAG,
                "子代理收尾未交付 session=$sessionId termination=${verdict.termination} reason=${verdict.reason}"
            )
        }
        val assistantRows = messages.filter { it.role == MessageRole.ASSISTANT.name }
        return Result(
            conclusion = conclusion,
            report = if (!verdict.accepted && report?.effectiveStatus == "complete") {
                report.copy(effectiveStatus = "partial", downgraded = true)
            } else report,
            verdict = verdict,
            inputTokens = assistantRows.sumOf { it.inputTokens },
            outputTokens = assistantRows.sumOf { it.outputTokens },
            changedFiles = evidence.writtenPaths.toList(),
        )
    }

    private fun excerpt(text: String): String {
        val trimmed = text.trim()
        return if (trimmed.length <= CONCLUSION_EXCERPT_MAX) trimmed
        else trimmed.take(CONCLUSION_EXCERPT_MAX) + "…（已截断）"
    }

    private fun renderFileList(files: List<String>): String =
        if (files.size <= CHANGED_FILES_LISTED_MAX) files.joinToString("、")
        else files.take(CHANGED_FILES_LISTED_MAX).joinToString("、") + " 等 ${files.size} 个文件"

    /**
     * 从子会话消息里收集核验证据：把 ASSISTANT 的 tool_calls 与对应 TOOL 行的成败配对，
     * 只采信执行成功的调用——命令取 `command` 原文，落盘取 `path`。
     */
    private fun collectEvidence(messages: List<AgentMessageEntity>): SubAgentClaimVerifier.Evidence {
        val callSucceeded = mutableMapOf<String, Boolean>()
        messages.filter { it.role == MessageRole.TOOL.name }.forEach { m ->
            m.toolCallId?.let { callSucceeded[it] = !m.isError }
        }

        val commands = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
        messages.filter { it.role == MessageRole.ASSISTANT.name }.forEach { m ->
            val calls = m.toolCallsJson?.let {
                runCatching { jsonCodec.decodeFromString<List<ToolCall>>(it) }.getOrNull()
            }.orEmpty()
            calls.forEach { call ->
                if (callSucceeded[call.id] != true) return@forEach
                when (call.name) {
                    "Bash" -> (call.arguments["command"] as? JsonPrimitive)?.contentOrNull
                        ?.let { commands += it.trim() }
                    "writeFile", "editFile" -> (call.arguments["path"] as? JsonPrimitive)?.contentOrNull
                        ?.let { paths += it.trim() }
                }
            }
        }
        return SubAgentClaimVerifier.Evidence(commands, paths)
    }

    /**
     * 结算证据：被写租约拦截的写入，以及「写过但最后一次失败」的落盘目标。
     * 只认结构化写工具（writeFile / editFile）——shell 写不在闸门范围，也无从判定。
     */
    private fun collectConclusionEvidence(messages: List<AgentMessageEntity>): SubAgentEvidence {
        val calls = mutableMapOf<String, Pair<String, String?>>()
        messages.filter { it.role == MessageRole.ASSISTANT.name }.forEach { m ->
            val json = m.toolCallsJson ?: return@forEach
            runCatching { jsonCodec.decodeFromString<List<ToolCall>>(json) }.getOrNull()
                ?.forEach { call ->
                    val path = (call.arguments["path"] as? JsonPrimitive)?.contentOrNull?.trim()
                    calls[call.id] = call.name to path
                }
        }

        val blocked = mutableListOf<String>()
        val lastSucceeded = mutableMapOf<String, Boolean>()
        messages.filter { it.role == MessageRole.TOOL.name }.forEach { m ->
            val callId = m.toolCallId ?: return@forEach
            val (name, path) = calls[callId] ?: return@forEach
            if (name != "writeFile" && name != "editFile") return@forEach
            val target = path?.takeIf { it.isNotBlank() } ?: return@forEach
            if (m.isError && m.content.contains(WriteLease.DENIAL_PREFIX)) {
                if (target !in blocked) blocked += target
                return@forEach
            }
            if (!m.isError) blocked.remove(target)
            lastSucceeded[target] = !m.isError
        }
        return SubAgentEvidence(
            blockedWrites = blocked,
            unresolvedWriteFailures = lastSucceeded.filterValues { !it }.keys.toList(),
        )
    }
}
